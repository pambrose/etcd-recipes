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
import kotlin.time.TimeSource

// The shortest attempt a bounded call makes, even once its deadline has passed
private val MIN_ATTEMPT = 1.milliseconds
private val TIMEOUT_SLACK = 1.milliseconds

/**
 * This RPC budget for a call bounded by [deadline] (`tryLock`, `tryAcquire`, a queue's `poll`):
 * no attempt outlives the deadline, except that each gets at least [minAttempt], and no retry
 * starts after it. Any earlier deadline still holds. Unchanged when [deadline] is null (an
 * unbounded call).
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
    attemptLimit = { minOf(attemptTimeout, (-deadline.elapsedNow() + TIMEOUT_SLACK).coerceAtLeast(minAttempt)) },
  )
}

/** This RPC budget for calls that are part of [scope]: they fail at once when it ends. */
internal fun RpcResilience.until(scope: RpcScope): RpcResilience = withBudget(scope = scope)

/**
 * This RPC budget for giving up something bound to a lease of [ttl] that is no longer renewed. etcd
 * does that by itself once the lease expires, so nothing under this budget (a retry, a second call)
 * goes on for longer than [ttl] from now. Its calls are in no [RpcScope]: that one ended may be the
 * reason for them.
 */
internal fun RpcResilience.forCleanup(ttl: Duration): RpcResilience = within(deadlineIn(ttl)).withBudget(scope = null)

/** This config with its RPC budget bounded by [deadline]; see [RpcResilience.within]. */
internal fun ResilienceConfig.within(deadline: ComparableTimeMark?): ResilienceConfig =
  if (deadline == null) this else copy(rpc = rpc.within(deadline))

// The least time each RPC gets in a call whose timeout is very short, or whose deadline passes
// while it still has an RPC to make: enough for a healthy etcd to answer
internal val MIN_RPC = 500.milliseconds

/** Ends a call bounded by a deadline: one of its RPCs failed for lack of time. */
internal class DeadlinePassedException(
  cause: Throwable,
) : EtcdRecipeRuntimeException("The deadline passed during an RPC", cause)

/** Whether this only says that a wait is over: its deadline passed, or its recipe was closed, during an RPC. */
internal fun Throwable.isWaitOver(): Boolean = this is DeadlinePassedException || isRpcEnded()

/**
 * [call], an RPC on behalf of something bounded by [deadline], which gets what is left of its time
 * (at least [MIN_RPC]) instead of the whole budget of [rpc]. Throws [DeadlinePassedException] when
 * it goes unanswered past the deadline: time ran out, which isn't a failure. For reads, and for
 * writes that are undone or harmless if they commit after that; see [RpcResilience.within].
 */
internal inline fun <T> rpcWithin(
  rpc: RpcResilience,
  deadline: ComparableTimeMark?,
  call: (RpcResilience) -> T,
): T =
  try {
    call(rpc.within(deadline, MIN_RPC))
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
  return await(deadline.timeLeft().inWholeNanoseconds, TimeUnit.NANOSECONDS) // doesn't wait when it's zero
}

/** Sleeps [pause], but not past [deadline]. */
internal fun pauseWithin(
  pause: Duration,
  deadline: ComparableTimeMark?,
) {
  val bounded = minOf(pause, deadline.timeLeft())
  if (bounded > Duration.ZERO) Thread.sleep(bounded.inWholeMilliseconds)
}

/** The deadline of a call that starts now and may take [timeout]; none when that is infinite. */
internal fun deadlineIn(timeout: Duration): ComparableTimeMark? =
  if (timeout.isInfinite()) null else TimeSource.Monotonic.markNow() + timeout

/** Whether [deadline] (if any) has passed. */
internal fun ComparableTimeMark?.hasPassed(): Boolean = this != null && hasPassedNow()

/** The time left until this deadline: never negative, and infinite when there is none. */
internal fun ComparableTimeMark?.timeLeft(): Duration =
  if (this == null) Duration.INFINITE else (-elapsedNow()).coerceAtLeast(Duration.ZERO)
