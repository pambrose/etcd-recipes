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
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

// The shortest attempt a bounded call makes, even once its deadline has passed
private val MIN_ATTEMPT = 1.milliseconds
private val TIMEOUT_SLACK = 1.milliseconds

/**
 * This RPC budget for a call bounded by [deadline] (`tryLock`, `tryAcquire`, a queue's `poll`):
 * no attempt outlives the deadline, except that each gets at least [minAttempt], and no retry
 * starts after it. Unchanged when [deadline] is null (an unbounded call).
 *
 * Not for a write whose outcome matters once it is sent, such as a queue's take: cut short, it
 * may still commit with nobody left to receive the item.
 */
internal fun RpcResilience.within(
  deadline: ComparableTimeMark?,
  minAttempt: Duration = MIN_ATTEMPT,
): RpcResilience {
  if (deadline == null) return this
  val base = retryPolicy
  return withBudget(
    { attempt, elapsed -> base.nextDelay(attempt, elapsed)?.takeIf { it < -deadline.elapsedNow() } },
    // Asked at the start of each attempt: a retry, or a later call under this budget, has less time
    // than the first. The RPC engine waits in whole milliseconds; the slack keeps an attempt that
    // times out from ending a hair before the deadline.
    attemptLimit = { (-deadline.elapsedNow() + TIMEOUT_SLACK).coerceAtLeast(minAttempt) },
  )
}

/** This RPC budget for a call made on behalf of something that may end: once it [hasEnded], no retry starts. */
internal fun RpcResilience.until(hasEnded: () -> Boolean): RpcResilience {
  val base = retryPolicy
  return withBudget({ attempt, elapsed -> if (hasEnded()) null else base.nextDelay(attempt, elapsed) })
}

/** This config with its RPC budget bounded by [deadline]; see [RpcResilience.within]. */
internal fun ResilienceConfig.within(deadline: ComparableTimeMark?): ResilienceConfig =
  if (deadline == null) this else copy(rpc = rpc.within(deadline))

// The least time each read gets in a call whose timeout is very short, or whose deadline passes
// while it still has a read to make: enough for a healthy etcd to answer
internal val MIN_READ = 500.milliseconds

/** Ends a call bounded by a deadline: one of its reads failed for lack of time. */
internal class DeadlinePassedException(
  cause: Throwable,
) : EtcdRecipeRuntimeException("The deadline passed during a read", cause)

/**
 * [read] on behalf of a call bounded by [deadline], which gets what is left of its time (at
 * least [MIN_READ]) instead of the whole budget of [rpc]. Throws [DeadlinePassedException] when
 * it goes unanswered past the deadline: time ran out, which isn't a failure of the call. For
 * reads only; see [RpcResilience.within].
 */
internal inline fun <T> readWithin(
  rpc: RpcResilience,
  deadline: ComparableTimeMark?,
  read: (RpcResilience) -> T,
): T =
  try {
    read(rpc.within(deadline, MIN_READ))
  } catch (e: EtcdRecipeRuntimeException) {
    if (deadline.hasPassed() && e.isRetriableRpcFailure()) throw DeadlinePassedException(e)
    throw e
  }

/**
 * What [call] returns, or null when it fails after [deadline] has passed. For RPCs bounded by that
 * deadline (see [RpcResilience.within]): the failure then means that time ran out.
 */
internal inline fun <T : Any> untilDeadline(
  deadline: ComparableTimeMark?,
  call: () -> T,
): T? =
  try {
    call()
  } catch (e: EtcdRecipeRuntimeException) {
    if (deadline.hasPassed()) null else throw e
  }

/** Waits for this latch, but not past [deadline]; whether it was released. */
internal fun CountDownLatch.awaitUntil(deadline: ComparableTimeMark?): Boolean {
  if (deadline == null) {
    await()
    return true
  }
  val remaining = -deadline.elapsedNow() // negative elapsed = time still left
  return await(remaining.inWholeNanoseconds, TimeUnit.NANOSECONDS) // doesn't wait when it's zero or less
}

/** Sleeps [pause], but not past [deadline]. */
internal fun pauseWithin(
  pause: Duration,
  deadline: ComparableTimeMark?,
) {
  val bounded = if (deadline == null) pause else minOf(pause, -deadline.elapsedNow())
  if (bounded > Duration.ZERO) Thread.sleep(bounded.inWholeMilliseconds)
}

/** Whether [deadline] (if any) has passed. */
internal fun ComparableTimeMark?.hasPassed(): Boolean = this != null && hasPassedNow()
