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

import io.etcd.jetcd.common.exception.ClosedClientException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Runs [check], the re-read that decides whether a parked waiter should wake, until it gets an
 * answer. After a watch recovery the awaited event may be gone for good, so that re-read is the
 * waiter's only way to learn of it: one that failed and wasn't repeated would leave it parked.
 *
 * Retries are paced by [policy], and the first failure is passed to [onFailure]. When the policy
 * gives up, or the client is closed, [onAbandoned] must fail the wait. [waitEnded] pauses for the
 * time it is given, or until the wait ends, and says whether it did. The waiter must signal that
 * end on every way out (a deadline, an interrupt) before it closes its watch, which waits for
 * this to return.
 *
 * Runs on the watch dispatcher's thread, so later events of the same watch wait for it. That
 * loses nothing: whatever they would report, the re-read sees.
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount")
internal fun recheckUntilAnswered(
  policy: RetryPolicy,
  waitEnded: (Duration) -> Boolean,
  onFailure: (Throwable) -> Unit,
  onAbandoned: (Throwable) -> Unit,
  check: () -> Unit,
) {
  val start = TimeSource.Monotonic.markNow()
  var attempt = 0
  while (true) {
    try {
      check()
      return
    } catch (e: Exception) {
      attempt += 1
      if (attempt == 1) onFailure(e)
      val delay = if (e.isClientClosed()) null else policy.nextDelay(attempt, start.elapsedNow())
      if (delay == null) {
        onAbandoned(e)
        return
      }
      if (waitEnded(delay)) return
    }
  }
}

/**
 * [recheckUntilAnswered] for a waiter parked on [latch], whose release ends the wait. [shouldWake]
 * says whether to release it. When the re-read is abandoned, [failure] is set before the latch is
 * released, so the waiter finds it.
 */
internal fun recheckUntilAnswered(
  policy: RetryPolicy,
  latch: CountDownLatch,
  failure: AtomicReference<Throwable?>,
  onFailure: (Throwable) -> Unit,
  shouldWake: () -> Boolean,
) = recheckUntilAnswered(
  policy,
  waitEnded = { pause -> latch.await(pause.inWholeMilliseconds, TimeUnit.MILLISECONDS) },
  onFailure = onFailure,
  onAbandoned = { e ->
    failure.store(e)
    latch.countDown()
  },
) { if (shouldWake()) latch.countDown() }

/** Whether this failure means the client itself is closed, so no retry can succeed. */
internal fun Throwable.isClientClosed(): Boolean =
  causeChain()
    .any { it is ClosedClientException || (it is StatusRuntimeException && it.status.code == Status.Code.CANCELLED) }
