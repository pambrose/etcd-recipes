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

import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.KeyValue
import io.etcd.recipes.common.EtcdCodec
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.asString

/**
 * Thrown by a typed queue's take when its codec can't decode the item it took. The item is no
 * longer in the queue, so one bad value doesn't block the items behind it; [value] is its raw
 * content, and the only copy left. Log it, store it, or enqueue it somewhere else (such as
 * through the `untyped` queue) if it must not be lost.
 *
 * @property key the etcd key the item was taken from
 * @property value the item's raw value
 */
class UndecodableItemException(
  val key: String,
  val value: ByteSequence,
  cause: Throwable,
) : EtcdRecipeRuntimeException("Took $key from its queue but can't decode its value: ${cause.message}", cause)

// Decodes an item that is already out of its queue: a failure must hand the raw value over.
@Suppress("TooGenericExceptionCaught")
internal fun <T> EtcdCodec<T>.decodeTaken(entry: KeyValue): T =
  try {
    decode(entry.value)
  } catch (e: Exception) {
    throw UndecodableItemException(entry.key.asString, entry.value, e)
  }
