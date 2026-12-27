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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Runs [check], the re-read that decides whether a parked waiter should wake, until it gets an
 * answer. An event the waiter needed may be gone for good, so that re-read can be its only way to
 * learn of it: one that failed and wasn't repeated could leave it parked.
 *
 * Retries are paced by [policy], and the first failure is passed to [onFailure]. What happens when
 * the policy gives up depends on [mayHaveLostEvents]. If the waiter's event may be lost,
 * [onAbandoned] must fail the wait, as it must when the client is closed. If not, the watch works
 * and will still deliver it, so the wait goes on: the re-read is then repeated at the default pace,
 * in case jetcd skipped an event while it resumed the watch by itself.
 *
 * [waitEnded] pauses for the time it is given, or until the wait ends, and says whether it did. The
 * waiter must signal that end on every way out (a deadline, an interrupt) before it closes its
 * watch, which waits for this to return.
 *
 * Runs on the watch dispatcher's thread, so later events of the same watch wait for it. That
 * loses nothing: whatever they would report, the re-read sees.
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount")
internal fun recheckUntilAnswered(
  policy: RetryPolicy,
  mayHaveLostEvents: Boolean,
  waitEnded: (Duration) -> Boolean,
  onFailure: (Throwable) -> Unit,
  onAbandoned: (Throwable) -> Unit,
  check: () -> Unit,
) {
  val fallback = if (mayHaveLostEvents) RetryPolicy.never else RetryPolicy.forever
  val start = TimeSource.Monotonic.markNow()
  var attempt = 0
  while (true) {
    try {
      check()
      return
    } catch (e: Exception) {
      if (e is DeadlinePassedException || e.isRpcEnded()) return // the waiter is on its way out
      attempt += 1
      if (attempt == 1) onFailure(e)
      val elapsed = start.elapsedNow()
      val delay =
        if (e.isClientClosed()) null else policy.nextDelay(attempt, elapsed) ?: fallback.nextDelay(attempt, elapsed)
      if (delay == null) {
        onAbandoned(e)
        return
      }
      if (waitEnded(delay)) return
    }
  }
}

/**
 * [recheckUntilAnswered] after [recovery], for a waiter parked on [latch], whose release ends the
 * wait. [shouldWake] says whether to release it. When the re-read is abandoned, [failure] is set
 * before the latch is released, so the waiter finds it.
 */
internal fun recheckUntilAnswered(
  policy: RetryPolicy,
  recovery: WatchRecoveryEvent,
  latch: CountDownLatch,
  failure: AtomicReference<Throwable?>,
  onFailure: (Throwable) -> Unit,
  shouldWake: () -> Boolean,
) = recheckUntilAnswered(
  policy,
  mayHaveLostEvents = recovery.mayHaveLostEvents(),
  waitEnded = { pause -> latch.await(pause.inWholeMilliseconds, TimeUnit.MILLISECONDS) },
  onFailure = onFailure,
  onAbandoned = { e ->
    failure.store(e)
    latch.countDown()
  },
) { if (shouldWake()) latch.countDown() }
