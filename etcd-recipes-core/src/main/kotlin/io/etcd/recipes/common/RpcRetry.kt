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

package io.etcd.recipes.common

import io.etcd.jetcd.common.exception.ClosedClientException
import io.etcd.jetcd.common.exception.ErrorCode
import io.etcd.jetcd.common.exception.EtcdException
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.TimeSource

private val RETRIABLE_CODES = setOf(ErrorCode.UNAVAILABLE, ErrorCode.INTERNAL, ErrorCode.DEADLINE_EXCEEDED)

// jetcd's KV, lease, and lock calls fail with raw gRPC statuses (only its older helpers
// convert them to EtcdException), so both forms must count.
private val RETRIABLE_STATUSES = setOf(Status.Code.UNAVAILABLE, Status.Code.INTERNAL, Status.Code.DEADLINE_EXCEEDED)

/**
 * Blocks on the future produced by [op], bounding each attempt with
 * [RpcResilience.operationTimeout] and retrying retriable failures (UNAVAILABLE /
 * INTERNAL / DEADLINE_EXCEEDED statuses, or an attempt timeout) under
 * [RpcResilience.retryPolicy]. Only for calls that are safe to repeat — reads, and
 * calls whose duplicate is harmless (unlock, lease grant); plain writes use [awaitRpc],
 * because a write that failed or timed out may still have been applied. Every failure
 * surfaces as [EtcdRecipeRuntimeException] with the original failure as cause:
 * non-retriable ones at once, retriable ones when the policy is exhausted. An interrupt,
 * during an attempt or the backoff, surfaces the same way with the interrupt flag
 * restored. Runs (and sleeps) on the caller's thread — this is the engine behind the
 * blocking extension API.
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount", "SwallowedException") // wrappers dropped, causes kept
internal fun <T> retryRpc(
  rpc: RpcResilience,
  opName: String,
  op: () -> CompletableFuture<T>,
): T {
  val start = TimeSource.Monotonic.markNow()
  var attempt = 0
  var failed = true
  try {
    var lastFailure: Throwable
    while (true) {
      attempt += 1
      try {
        rpc.scope?.checkNotEnded()
        val result = op().awaitBounded(rpc) { e, _ -> throw e } // a timeout is a retriable failure
        failed = false
        return result
      } catch (e: InterruptedException) {
        throw interrupted(opName, e)
      } catch (e: Exception) {
        val cause = e.unwrapped()
        if (!cause.isRetriableRpcFailure()) throw EtcdRecipeRuntimeException("$opName failed: ${cause.message}", cause)
        lastFailure = cause
      }
      val delay = rpc.retryPolicy.nextDelay(attempt, start.elapsedNow())
        ?: throw EtcdRecipeRuntimeException("$opName failed after $attempt attempts", lastFailure)
      if (delay > Duration.ZERO) backOff(rpc, opName, delay)
    }
  } finally {
    rpc.metrics.recordRpc(opName, start.elapsedNow(), attempt, failed)
  }
}

// Sleeps for [delay], but no longer than the RPC's scope lasts.
private fun backOff(
  rpc: RpcResilience,
  opName: String,
  delay: Duration,
) {
  val scope = rpc.scope
  try {
    if (scope == null) Thread.sleep(delay.inWholeMilliseconds) else scope.pause(delay)
  } catch (e: InterruptedException) {
    throw interrupted(opName, e)
  }
}

// Blocks on the future with the operation timeout applied, and no longer than the RPC's scope
// lasts; on timeout it cancels the future and runs [onTimeout] (which must not return). No retry
// or metrics — pure await.
private fun <T> CompletableFuture<T>.awaitBounded(
  rpc: RpcResilience,
  onTimeout: (TimeoutException, Duration) -> Nothing,
): T {
  val scope = rpc.scope ?: return awaitAttempt(rpc, onTimeout)
  return scope.awaitIn(this) { awaitAttempt(rpc, onTimeout) }
}

private fun <T> CompletableFuture<T>.awaitAttempt(
  rpc: RpcResilience,
  onTimeout: (TimeoutException, Duration) -> Nothing,
): T {
  val timeout = rpc.attemptTimeout
  if (!timeout.isFinite()) return get()
  return try {
    get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
  } catch (e: TimeoutException) {
    cancel(true)
    onTimeout(e, timeout)
  }
}

// Restores the interrupt flag that catching InterruptedException cleared, so callers up
// the stack still see it, and reports the interrupt the same way as any other failure.
private fun interrupted(
  opName: String,
  e: InterruptedException,
): EtcdRecipeRuntimeException {
  Thread.currentThread().interrupt()
  return EtcdRecipeRuntimeException("$opName interrupted", e)
}

// future.get wraps the real failure in an ExecutionException (CompletionException from
// join-style paths); report the failure itself.
private fun Throwable.unwrapped(): Throwable =
  if ((this is ExecutionException || this is CompletionException) && cause != null) cause!! else this

// The statuses by which etcd, or the client, turns a call down without carrying it out. Any other
// failure leaves that open: a proxy that resets a stream, say, gives CANCELLED or UNKNOWN to a
// transaction that may have committed.
private val REFUSAL_STATUSES =
  setOf(
    Status.Code.INVALID_ARGUMENT,
    Status.Code.NOT_FOUND,
    Status.Code.ALREADY_EXISTS,
    Status.Code.PERMISSION_DENIED,
    Status.Code.RESOURCE_EXHAUSTED,
    Status.Code.FAILED_PRECONDITION,
    Status.Code.OUT_OF_RANGE,
    Status.Code.UNIMPLEMENTED,
    Status.Code.UNAUTHENTICATED,
  )

/** This failure, then its cause, the cause's cause, and so on. */
internal fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause.takeIf { c -> c !== it } }

// internal: the suspend RPC engine in io.etcd.recipes.coroutines shares this predicate
internal fun Throwable.isRetriableRpcFailure(): Boolean =
  causeChain().any { t ->
    t is TimeoutException ||
      (t is EtcdException && t.errorCode in RETRIABLE_CODES) ||
      (t is StatusRuntimeException && t.status.code in RETRIABLE_STATUSES) ||
      (t is StatusException && t.status.code in RETRIABLE_STATUSES)
  }

private fun Throwable.refusalStatus(): Status.Code? =
  causeChain()
    .mapNotNull { t ->
      when (t) {
        is EtcdException -> Status.Code.entries.find { it.name == t.errorCode.name }
        is StatusRuntimeException -> t.status.code
        is StatusException -> t.status.code
        else -> null
      }
    }.firstOrNull { it in REFUSAL_STATUSES }

/** Whether etcd turned the call down, so that it had no effect and won't have one later. */
internal fun Throwable.isRefusal(): Boolean = refusalStatus() != null

/** Whether etcd turned the call down and would again. (RESOURCE_EXHAUSTED may pass: "too many requests".) */
internal fun Throwable.isLastingRefusal(): Boolean =
  refusalStatus().let { it != null && it != Status.Code.RESOURCE_EXHAUSTED }

/**
 * Whether this failure means the client itself is closed, so no retry can succeed. Its watches and
 * keep-alives then throw [ClosedClientException]; its other calls are rejected by jetcd's executor.
 */
internal fun Throwable.isClientClosed(): Boolean =
  causeChain().any { it is ClosedClientException || it is RejectedExecutionException }

/**
 * Blocks on [future] with the [RpcResilience.operationTimeout] applied but NO retry —
 * for transactions and plain writes (put, delete, compact), whose failed or timed-out
 * attempts may still have been applied, so a blind retry could re-apply one after a newer
 * write; retry decisions belong to the recipes' own loops. Every failure, including a
 * timeout or an interrupt (with the interrupt flag restored), surfaces as
 * [EtcdRecipeRuntimeException] with the original failure as cause.
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount", "SwallowedException") // wrappers dropped, causes kept
internal fun <T> awaitRpc(
  rpc: RpcResilience,
  opName: String,
  future: CompletableFuture<T>,
): T {
  val start = TimeSource.Monotonic.markNow()
  var failed = true
  try {
    val result =
      future.awaitBounded(rpc) { e, timeout ->
        throw EtcdRecipeRuntimeException("$opName timed out after $timeout", e)
      }
    failed = false
    return result
  } catch (e: InterruptedException) {
    throw interrupted(opName, e)
  } catch (e: EtcdRecipeRuntimeException) {
    throw e
  } catch (e: Exception) {
    val cause = e.unwrapped()
    throw EtcdRecipeRuntimeException("$opName failed: ${cause.message}", cause)
  } finally {
    rpc.metrics.recordRpc(opName, start.elapsedNow(), attempts = 1, failed = failed)
  }
}
