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

package io.etcd.recipes.common

/**
 * A close whose requests have been sent, and which has only etcd's answers to wait for. Doing the
 * two steps apart lets several be closed at the same time: see [closeTogether].
 */
internal fun interface PendingClose {
  fun await()

  companion object {
    val DONE = PendingClose { }
  }
}

/**
 * Closes all of these at the same time: every [begin] sends its requests before the first answer is
 * awaited. Each wait is limited to the TTL of the lease it gives up, so with an etcd that doesn't
 * answer they take about one TTL in all. One that fails doesn't keep the rest from being closed.
 */
internal fun <T> Collection<T>.closeTogether(
  onFailure: (Throwable) -> Unit,
  begin: (T) -> PendingClose,
) {
  val pending = mapNotNull { item -> runCatching { begin(item) }.onFailure(onFailure).getOrNull() }
  pending.forEach { close -> runCatching { close.await() }.onFailure(onFailure) }
}
