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

package io.etcd.recipes.queue

import com.pambrose.common.time.timeUnitToDuration
import io.etcd.jetcd.Client
import io.etcd.recipes.common.EtcdCodec
import io.etcd.recipes.common.ResilienceConfig
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Scopes a [TypedDistributedPriorityQueue] to [receiver], closing it on exit. */
@JvmOverloads
fun <T, R> withTypedDistributedPriorityQueue(
  client: Client,
  queuePath: String,
  codec: EtcdCodec<T>,
  minimumWaitTime: Duration = 0.milliseconds,
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  receiver: TypedDistributedPriorityQueue<T>.() -> R,
): R = TypedDistributedPriorityQueue(client, queuePath, codec, minimumWaitTime, resilience).use { it.receiver() }

/**
 * A typed priority queue: a [DistributedPriorityQueue] with values marshalled through [codec], so
 * callers enqueue and dequeue [T] instead of raw `ByteSequence`. The full connector API stays
 * reachable through [untyped].
 *
 * A take that gets an item [codec] can't decode throws an [UndecodableItemException] carrying
 * its raw value. The item is then out of the queue, so it doesn't block the ones behind it.
 */
class TypedDistributedPriorityQueue<T>(
  val untyped: DistributedPriorityQueue,
  // internal: the suspending twins in io.etcd.recipes.coroutines decode with it
  internal val codec: EtcdCodec<T>,
) : Closeable {
  @JvmOverloads
  constructor(
    client: Client,
    queuePath: String,
    codec: EtcdCodec<T>,
    minimumWaitTime: Duration = 0.milliseconds,
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  ) : this(DistributedPriorityQueue(client, queuePath, minimumWaitTime, resilience), codec)

  fun enqueue(
    value: T,
    priority: Int,
  ) = untyped.enqueue(codec.encode(value), priority)

  fun enqueue(
    value: T,
    priority: UShort,
  ) = untyped.enqueue(codec.encode(value), priority)

  fun dequeue(): T = codec.decodeTaken(untyped.nextEntry())

  fun tryDequeue(): T? = untyped.tryDequeueEntry()?.let(codec::decodeTaken)

  fun poll(timeout: Duration): T? = untyped.nextEntry(timeout)?.let(codec::decodeTaken)

  fun poll(
    timeout: Long,
    timeUnit: TimeUnit,
  ): T? = poll(timeUnitToDuration(timeout, timeUnit))

  val size: Int get() = untyped.size

  override fun close() = untyped.close()
}
