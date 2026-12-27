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

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Configures retry and timeout behavior for the blocking RPC calls in the
 * extension layer ([putValue], [getValue], [deleteKey], [leaseGrant], ...).
 *
 * Pre-0.12, every RPC blocked on an unbounded `future.get()` — with jetcd's
 * default `waitForReady` semantics, a call issued against an unreachable server
 * parked forever. [operationTimeout] bounds each attempt, and [retryPolicy]
 * retries attempts that failed with a retriable status (UNAVAILABLE, INTERNAL,
 * DEADLINE_EXCEEDED) or timed out — for reads, and for [unlock] and [leaseGrant], whose
 * duplicates are harmless.
 *
 * Plain writes ([putValue], [deleteKey], [deleteChildren], [compact]) and transactions
 * ([transaction]) are never retried regardless of policy: a write that failed or timed
 * out is ambiguous (it may have been applied, or may still land later), and retry
 * decisions belong to the recipes' own loops. The timeout still applies. Every failure
 * surfaces as [EtcdRecipeRuntimeException] with the original failure as its cause.
 */
class RpcResilience
  @JvmOverloads
  constructor(
    val retryPolicy: RetryPolicy = RetryPolicy.bounded(maxAttempts = 4, delay = 250.milliseconds),
    /** Per-attempt deadline; [Duration.INFINITE] restores unbounded waiting. */
    val operationTimeout: Duration = 30.seconds,
    val metrics: EtcdMetrics = EtcdMetrics.NoOp,
  ) {
    fun withMetrics(metrics: EtcdMetrics): RpcResilience = withBudget(metrics = metrics)

    // How long an attempt starting now may take at most, for a budget bounded by a deadline
    private var attemptLimit: (() -> Duration)? = null

    /** What these RPCs are part of, whose end ends them; null when nothing does. The suspending RPCs ignore it. */
    internal var scope: RpcScope? = null
      private set

    /** The timeout for an attempt that starts now: [operationTimeout], or less when a deadline is near. */
    internal val attemptTimeout: Duration
      get() = attemptLimit?.let { limit -> minOf(operationTimeout, limit()) } ?: operationTimeout

    // Here rather than at its callers in Deadlines.kt: with a constructor call in a file compiled
    // before this one, Kotlin 2.5.0 leaves out some of the constructor's @JvmOverloads variants,
    // which Java clients use (make api-check notices).
    internal fun withBudget(
      retryPolicy: RetryPolicy = this.retryPolicy,
      attemptLimit: (() -> Duration)? = this.attemptLimit,
      metrics: EtcdMetrics = this.metrics,
      scope: RpcScope? = this.scope,
    ): RpcResilience =
      RpcResilience(retryPolicy, operationTimeout, metrics).also {
        it.attemptLimit = attemptLimit
        it.scope = scope
      }

    companion object {
      @JvmField
      val DEFAULT = RpcResilience()

      @JvmField
      val DISABLED = RpcResilience(RetryPolicy.never, operationTimeout = Duration.INFINITE)

      /**
       * For reachability probes (`ping`, health checks, RPC-backed gauges): one attempt,
       * bounded at 2 seconds, so a probe answers quickly during the outage it exists to
       * detect instead of retrying for minutes.
       */
      @JvmField
      val PROBE = RpcResilience(RetryPolicy.never, operationTimeout = 2.seconds)
    }
  }
