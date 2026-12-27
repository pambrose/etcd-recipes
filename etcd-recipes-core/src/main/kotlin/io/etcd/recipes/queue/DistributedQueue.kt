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

import com.pambrose.common.util.length
import com.pambrose.common.util.randomId
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.options.GetOption.SortTarget
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.asByteSequence
import java.util.Locale
import kotlin.time.TimeSource

fun <T> withDistributedQueue(
  client: Client,
  queuePath: String,
  receiver: DistributedQueue.() -> T,
): T = DistributedQueue(client, queuePath).use { it.receiver() }

class DistributedQueue
  @JvmOverloads
  constructor(
    client: Client,
    queuePath: String,
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  ) : AbstractQueue(client, queuePath, SortTarget.MOD, resilience) {
  override val exceptionContext get() = "DistributedQueue[$queuePath]"

  fun enqueue(value: String) = enqueue(value.asByteSequence)

  fun enqueue(value: Int) = enqueue(value.asByteSequence)

  fun enqueue(value: Long) = enqueue(value.asByteSequence)

  fun enqueue(value: ByteSequence) {
    checkCloseNotCalled()
    val start = TimeSource.Monotonic.markNow()
    client.createUniqueKey(value, resilience.rpc) {
      keyFormat.format(Locale.ROOT, queuePath, System.currentTimeMillis(), randomId(ITEM_KEY_SUFFIX_LENGTH))
    }
    resilience.metrics.recordQueue("enqueue", queuePath, start.elapsedNow())
  }

  /**
   * Enqueues every value in one transaction (all-or-nothing). Entries share the
   * transaction's revision; their keys embed the argument index so within-batch
   * order follows argument order.
   *
   * A batch is limited by etcd's `--max-txn-ops` setting, 128 operations by default: a larger
   * one enqueues nothing and throws an [EtcdRecipeRuntimeException] that says so.
   */
  fun enqueueAll(values: Collection<ByteSequence>) {
    checkCloseNotCalled()
    if (values.isEmpty()) return
    val start = TimeSource.Monotonic.markNow()
    client.createUniqueKeys(values.toList(), resilience.rpc) {
      val millis = System.currentTimeMillis()
      values.indices.map { index ->
        batchKeyFormat.format(Locale.ROOT, queuePath, millis, index, randomId(ITEM_KEY_SUFFIX_LENGTH))
      }
    }
    resilience.metrics.recordQueue("enqueue", queuePath, start.elapsedNow())
  }

  companion object {
    private val keyFormat = "%s/%0${Long.MAX_VALUE.length}d-%s"
    private val batchKeyFormat = "%s/%0${Long.MAX_VALUE.length}d-%05d-%s"
  }
}
