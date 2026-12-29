/*
 * Copyright © 2026 Paul Ambrose
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.etcd.recipes.queue

import com.pambrose.common.time.timeUnitToDuration
import com.pambrose.common.util.sleep
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.op.CmpTarget
import io.etcd.jetcd.options.GetOption.SortTarget
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.doesNotExist
import io.etcd.recipes.common.getLastChild
import io.etcd.recipes.common.lessThan
import io.etcd.recipes.common.setTo
import io.etcd.recipes.common.transaction
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

fun <T> withDistributedPriorityQueue(
  client: Client,
  queuePath: String,
  minimumWaitTime: Duration = 0.milliseconds,
  receiver: DistributedPriorityQueue.() -> T,
): T = DistributedPriorityQueue(client, queuePath, minimumWaitTime).use { it.receiver() }

class DistributedPriorityQueue
  @JvmOverloads
  constructor(
    client: Client,
    queuePath: String,
    val minimumWaitTime: Duration,
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  ) : AbstractQueue(client, queuePath, SortTarget.KEY, resilience) {
  /** [minimumWaitTime] in [unit]: the constructor Java can call (a Kotlin `Duration` hides the other). */
  @JvmOverloads
  constructor(
    client: Client,
    queuePath: String,
    minimumWaitTime: Long,
    unit: TimeUnit,
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  ) : this(client, queuePath, timeUnitToDuration(minimumWaitTime, unit), resilience)

  override val exceptionContext get() = "DistributedPriorityQueue[$queuePath]"

  // Serializes this instance's enqueues, and guards lastWriteTime. Not the instance's monitor, which
  // close() needs: it would wait for an enqueue that etcd isn't answering.
  private val enqueueLock = Any()
  private var lastWriteTime = TimeSource.Monotonic.markNow()

  fun enqueue(
    value: String,
    priority: Int,
  ) = enqueue(value.asByteSequence, priority.toCheckedPriority())

  fun enqueue(
    value: Int,
    priority: Int,
  ) = enqueue(value.asByteSequence, priority.toCheckedPriority())

  fun enqueue(
    value: Long,
    priority: Int,
  ) = enqueue(value.asByteSequence, priority.toCheckedPriority())

  fun enqueue(
    value: ByteSequence,
    priority: Int,
  ) = enqueue(value, priority.toCheckedPriority())

  fun enqueue(
    value: String,
    priority: UShort,
  ) = enqueue(value.asByteSequence, priority)

  fun enqueue(
    value: Int,
    priority: UShort,
  ) = enqueue(value.asByteSequence, priority)

  fun enqueue(
    value: Long,
    priority: UShort,
  ) = enqueue(value.asByteSequence, priority)

  fun enqueue(
    value: ByteSequence,
    priority: UShort,
  ) {
    checkCloseNotCalled()
    val start = TimeSource.Monotonic.markNow()
    val prefix = "%s/%05d".format(Locale.ROOT, queuePath, priority.toInt())
    newSequentialKV(prefix, value, closableRpc)
    resilience.metrics.recordQueue("enqueue", queuePath, start.elapsedNow())
  }

  // Validate Int priorities rather than silently truncating them. priority.toUShort()
  // wraps mod 65536 (e.g. 70000 -> 4464, -1 -> 65535), which would file the entry in
  // the wrong sort bucket with no diagnostic.
  private fun Int.toCheckedPriority(): UShort {
    require(this in 0..UShort.MAX_VALUE.toInt()) { "priority must be in 0..${UShort.MAX_VALUE.toInt()}, was $this" }
    return toUShort()
  }

  // A priority's keys are numbered, and restart once it empties, so an enqueue can reuse the key
  // of an item that a cancelled receive is about to put back. That item then goes to the end of
  // its priority. Not under closableRpc: close() must neither prevent nor end this, or the item is
  // lost.
  override fun reinsert(
    takenKey: String,
    value: ByteSequence,
  ) = newSequentialKV(takenKey.substringBeforeLast('/'), value, resilience.rpc)

  // [readRpc] is for finding the key only: the write that adds the item is never cut short.
  private fun newSequentialKV(
    prefix: String,
    value: ByteSequence,
    readRpc: RpcResilience,
  ) {
    synchronized(enqueueLock) {
      val elapsed = lastWriteTime.elapsedNow()
      if (elapsed < minimumWaitTime) {
        sleep(minimumWaitTime - elapsed)
      }

      // Optimistic-concurrency retry loop. The CAS below is guarded on the base
      // key's mod revision, so two producers enqueuing at the same priority from
      // different instances can compute the same sequence number and one loses the
      // CAS. That is ordinary contention, not an error: re-read getLastChild for a
      // fresh sequence number and a fresh header revision, then retry — mirroring
      // dequeue()'s retry-on-CAS-conflict loop. enqueueLock only serializes this
      // instance's writers; cross-instance correctness comes from this retry.
      repeat(MAX_ENQUEUE_ATTEMPTS) { attempt ->
        val resp = client.getLastChild(prefix, SortTarget.KEY, readRpc)
        val kvs = resp.kvs

        var newSeqNum = 0
        if (kvs.isNotEmpty()) {
          val fields = kvs.first().key.asString.split("/")
          newSeqNum = fields[(fields.size) - 1].toInt() + 1
        }

        val txn =
          client.transaction(resilience.rpc) {
            val newKey = "%s/%016d".format(Locale.ROOT, prefix, newSeqNum)
            val baseKey = "__$prefix"
            // baseKey guards against other enqueues, and newKey against an item that a
            // cancelled receive put back since the read, which would otherwise be overwritten
            If(lessThan(baseKey, CmpTarget.modRevision(resp.header.revision + 1)), newKey.doesNotExist)
            Then(baseKey setTo "", newKey setTo value)
          }

        if (txn.isSucceeded) {
          lastWriteTime = TimeSource.Monotonic.markNow()
          return
        }

        logger.debug { "Lost enqueue CAS for $prefix on attempt ${attempt + 1}, retrying" }
      }

      throw EtcdRecipeRuntimeException("Failed to enqueue to $queuePath after $MAX_ENQUEUE_ATTEMPTS attempts")
    }
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    // Upper bound on optimistic-CAS retries before surfacing failure. Each round
    // guarantees forward progress (one same-priority producer always wins), so this
    // only trips under pathological sustained contention.
    private const val MAX_ENQUEUE_ATTEMPTS = 50
  }
}
