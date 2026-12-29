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

import io.etcd.jetcd.Client
import io.etcd.jetcd.common.exception.ErrorCode
import io.etcd.jetcd.common.exception.EtcdException
import io.etcd.jetcd.lease.LeaseGrantResponse
import io.etcd.jetcd.lease.LeaseKeepAliveResponse
import io.etcd.jetcd.support.CloseableClient
import io.etcd.jetcd.support.Observers
import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.MDC
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

// How long close() waits for the healer's thread to finish
private val HEALER_WAIT = 5.seconds

/**
 * A keep-alive that survives lease expiry.
 *
 * jetcd auto-restarts the keep-alive stream after transient errors with observers
 * kept, so renewal resumes by itself; those surface as [LeaseEvent.Suspended], then
 * [LeaseEvent.Restored] with the same old and new id once a renewal succeeds.
 * What jetcd reports as *gone* — `onCompleted` (renewal stopped past the TTL) or a
 * NOT_FOUND "requested lease not found" — triggers healing: resume renewing the lease if
 * etcd still holds it after all, else re-grant it, re-run the establish hook to re-create
 * the owned keys, and re-register the keep-alive, paced by the configured [RetryPolicy].
 *
 * Threading: jetcd delivers lease-stream callbacks on its own scheduler; everything
 * here hops onto a dedicated single-thread executor so the blocking heal RPCs (and
 * listener callbacks) stay off jetcd's threads. Backoff delays are scheduled, never
 * slept, so [close] can cancel a pending attempt immediately.
 */
class SelfHealingKeepAlive internal constructor(
  private val client: Client,
  private val ttl: Duration,
  private val resilience: LeaseResilience,
  private val rpc: RpcResilience,
  private val leaseListener: LeaseListener?,
  // Given the RPC budget to use: a heal's calls end with close(), which would otherwise wait for them
  private val establish: (lease: LeaseGrantResponse, rpc: RpcResilience) -> Boolean,
) : Closeable {
  // The healer's thread, so close() from a lease listener running on it doesn't wait on itself
  @Volatile
  private var healerThread: Thread? = null

  // The creator's logging context, applied to every heal task and lease event
  private val mdc: Map<String, String>? = MDC.getCopyOfContextMap()

  private val healer: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "etcd-lease-healer").apply {
        isDaemon = true
        healerThread = this
      }
    }
  private val closed = AtomicBoolean(false)

  // A heal attempt's RPCs, which close() would otherwise wait for
  private val healRpcs = RpcScope()
  private val healHookRpc = rpc.until(healRpcs)

  // Set when a transient stream error was reported; the next renewal reports the recovery
  private val transientlySuspended = AtomicBoolean(false)
  private val lock = Any() // guards lease, registration + pendingAttempt against close() racing a heal

  @Volatile
  private var lease: LeaseGrantResponse? = null
  private var registration: CloseableClient? = null
  private var pendingAttempt: ScheduledFuture<*>? = null

  @Volatile
  private var healthy = true

  // Healer-thread-confined after the initial establish:
  private var healing = false
  private var attempt = 0
  private var healStart: TimeMark? = null
  private var lastCause: Throwable? = null

  val currentLeaseId: Long get() = lease?.id ?: -1L
  val isHealthy: Boolean get() = healthy && !closed.load()

  // The grant runs under the caller's own RPC budget: a recipe configured for a
  // short operation timeout must not sit through RpcResilience.DEFAULT's 30s x 5
  // before reporting that etcd is unreachable.
  @Suppress("TooGenericExceptionCaught")
  internal fun start() {
    val granted = client.leaseGrant(ttl, rpc)
    val established =
      try {
        establish(granted, rpc)
      } catch (e: Throwable) {
        // Nothing is holding the lease if the hook blew up part-way, so release it
        // here rather than strand it in etcd until its TTL runs out.
        client.leaseRevoke(granted, rpc)
        throw e
      }
    if (!established) {
      client.leaseRevoke(granted, rpc)
      throw EstablishDeclinedException(granted.id)
    }
    val _ = keep(granted) // nobody can have closed it yet
  }

  override fun close() {
    val _ = beginClose().await()
  }

  /**
   * [close], up to its waits: for etcd to answer the lease's revoke, and for the healer, which may
   * be running a listener, to finish.
   */
  internal fun beginClose(): PendingClose {
    if (!closed.compareAndSet(false, true)) return PendingClose.DONE
    healRpcs.end()
    val current =
      synchronized(lock) {
        pendingAttempt?.cancel(false)
        registration?.close()
        registration = null
        lease
      }
    healer.shutdown()
    val revoke = current?.let { client.beginLeaseRevoke(it, rpc) } ?: PendingClose.DONE
    val healerDeadline = deadlineIn(HEALER_WAIT)
    return PendingClose {
      awaitHealer(healerDeadline)
      revoke.await()
    }
  }

  private fun awaitHealer(deadline: ComparableTimeMark?) {
    // close() from a listener on the healer can't wait for itself to finish
    if (Thread.currentThread() === healerThread) return
    try {
      if (!healer.awaitTermination(deadline.timeLeft().inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
        logger.warn { "Lease healer did not terminate within $HEALER_WAIT; a heal attempt may still be running" }
      }
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  // Makes [granted] the lease to renew, and to revoke in the end. Returns false, and does neither,
  // when close() came first: it didn't see this lease.
  private fun keep(granted: LeaseGrantResponse): Boolean =
    synchronized(lock) {
      val isOpen = !closed.load()
      if (isOpen) {
        registration?.close()
        lease = granted
        registration = register(granted)
      }
      isOpen
    }

  private fun register(granted: LeaseGrantResponse): CloseableClient =
    client.leaseClient.keepAlive(
      granted.id,
      Observers.builder<LeaseKeepAliveResponse>()
        .onNext { next ->
          logger.debug { "KeepAlive next resp: $next" }
          resilience.metrics.incrementKeepAlive("renewal", granted.id)
          // jetcd restarted the stream after a transient error and renewal resumed: say so,
          // or listeners (and connectionState) would stay SUSPENDED for good.
          if (transientlySuspended.compareAndSet(true, false)) {
            dispatch { emit(LeaseEvent.Restored(granted.id, granted.id)) }
          }
        }
        .onError { e -> onStreamEvent(granted, e) }
        .onCompleted { onStreamEvent(granted, null) }
        .build(),
    )

  // jetcd semantics: onCompleted = the lease outlived its TTL unrenewed (DeadLine
  // service); onError(NOT_FOUND "requested lease not found") = etcd reports the
  // lease gone. Both mean expired -> heal. Any other onError is transient: jetcd
  // restarts the stream itself with this observer still registered.
  private fun onStreamEvent(
    granted: LeaseGrantResponse,
    error: Throwable?,
  ) {
    if (closed.load()) return
    if (granted.id != lease?.id) return // stale generation
    val expired = error == null || error.isLeaseNotFound()
    dispatch {
      if (expired) {
        startHeal(granted.id, error)
      } else {
        transientlySuspended.store(true)
        emit(LeaseEvent.Suspended(granted.id, error))
      }
    }
  }

  private fun dispatch(task: () -> Unit) {
    try {
      healer.execute {
        if (closed.load()) return@execute
        withMdc(mdc) { runCatching(task).onFailure { e -> logger.error(e) { "Lease healer task threw" } } }
      }
    } catch (_: RejectedExecutionException) {
      // closed concurrently; nothing left to heal
    }
  }

  private fun startHeal(
    expiredLeaseId: Long,
    cause: Throwable?,
  ) {
    if (healing) return
    healing = true
    healthy = false
    lastCause = cause
    logger.warn(cause) { "Lease $expiredLeaseId expired; attempting to re-grant and re-establish" }
    emit(LeaseEvent.Expired(expiredLeaseId, cause))
    attempt = 0
    healStart = TimeSource.Monotonic.markNow()
    scheduleNextAttempt(expiredLeaseId)
  }

  private fun scheduleNextAttempt(expiredLeaseId: Long) {
    attempt += 1
    val elapsed = healStart?.elapsedNow() ?: Duration.ZERO
    val delay = resilience.retryPolicy.nextDelay(attempt, elapsed)
    if (delay == null) {
      logger.error(lastCause) { "Abandoning lease heal: retry policy exhausted after ${attempt - 1} attempts" }
      emit(LeaseEvent.Failed(expiredLeaseId, lastCause))
      return
    }
    synchronized(lock) {
      if (closed.load()) return
      pendingAttempt =
        healer.schedule(
          { withMdc(mdc) { runAttempt(expiredLeaseId) } },
          delay.inWholeMilliseconds,
          TimeUnit.MILLISECONDS,
        )
    }
  }

  @Suppress("TooGenericExceptionCaught", "ReturnCount")
  private fun runAttempt(expiredLeaseId: Long) {
    if (closed.load()) return
    try {
      if (resumeIfStillAlive(expiredLeaseId)) return
      val granting =
        client.leaseClient.grant(
          ttl.toDouble(DurationUnit.SECONDS).toLong(),
          resilience.healOperationTimeout.inWholeMilliseconds,
          TimeUnit.MILLISECONDS,
        )
      val granted = healRpcs.awaitIn(granting) { granting.get() }
      if (!runEstablishForHeal(granted, expiredLeaseId)) return
      if (!keep(granted)) {
        client.leaseRevoke(granted, rpc)
        return
      }
      healing = false
      healthy = true
      logger.info { "Lease healed: $expiredLeaseId -> ${granted.id} (attempt $attempt)" }
      emit(LeaseEvent.Restored(expiredLeaseId, granted.id))
    } catch (e: Throwable) {
      if (closed.load()) return
      lastCause = e
      scheduleNextAttempt(expiredLeaseId)
    }
  }

  // jetcd reports a lease "gone" from its own client-side deadline (last renewal + TTL),
  // not from etcd. After an etcd leader change the new leader extends every lease, so the
  // lease — and the keys bound to it — can still be alive. Re-granting then makes the
  // establish CAS lose to this recipe's own still-live key, which ends healing for good,
  // and the old lease lapses unrenewed a few seconds later. So try to renew it first, and if
  // that works, resume renewing it.
  @Suppress("ReturnCount")
  private fun resumeIfStillAlive(expiredLeaseId: Long): Boolean {
    val current = lease?.takeIf { it.id == expiredLeaseId } ?: return false
    if (!renewOnce(expiredLeaseId)) return false
    if (!keep(current)) return true
    healing = false
    healthy = true
    logger.info { "Lease $expiredLeaseId was still alive in etcd; resumed renewing it" }
    emit(LeaseEvent.Restored(expiredLeaseId, expiredLeaseId))
    return true
  }

  // Whether etcd still held the lease, now renewed for a full TTL. (Its remaining TTL can't
  // tell: etcd rounds that down, so it reads 0 for all of a live lease's last second.) When
  // etcd says the lease is gone, so are its keys. Another refusal that would never change (no
  // permission to renew, say) counts as gone too. Any other failure throws: the lease may still
  // be alive, so the heal asks again later rather than re-grant.
  @Suppress("TooGenericExceptionCaught")
  private fun renewOnce(leaseId: Long): Boolean =
    try {
      val renewing = client.leaseClient.keepAliveOnce(leaseId)
      healRpcs.awaitIn(renewing) {
        renewing.get(resilience.healOperationTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
      }
      true
    } catch (e: Exception) {
      if (e is InterruptedException || !e.isLastingRefusal()) throw e
      if (!e.isLeaseNotFound()) logger.debug(e) { "keepAliveOnce($leaseId) was refused; re-granting" }
      false
    }

  // Returns false (after emitting Failed) when the establish hook declines the new
  // lease — ownership is gone and must not be reclaimed. A hook that throws revokes the
  // new lease first, as start() does: nothing holds it, and a CAS that committed before
  // the throw would otherwise leave its key bound to a lease nobody renews.
  @Suppress("TooGenericExceptionCaught")
  private fun runEstablishForHeal(
    granted: LeaseGrantResponse,
    expiredLeaseId: Long,
  ): Boolean {
    val established =
      try {
        establish(granted, healHookRpc)
      } catch (e: Throwable) {
        client.leaseRevoke(granted, rpc)
        throw e
      }
    if (established) return true
    client.leaseRevoke(granted, rpc)
    logger.warn { "Establish hook declined healed lease ${granted.id}; abandoning heal of $expiredLeaseId" }
    emit(LeaseEvent.Failed(expiredLeaseId, lastCause))
    return false
  }

  private fun emit(event: LeaseEvent) {
    resilience.metrics.incrementKeepAlive(leaseKind(event), leaseIdOf(event))
    runCatching { leaseListener?.onLeaseEvent(event) }
      .onFailure { e -> logger.error(e) { "Lease listener threw on $event" } }
  }

  private fun leaseKind(event: LeaseEvent): String =
    when (event) {
      is LeaseEvent.Suspended -> "suspended"
      is LeaseEvent.Expired -> "expired"
      is LeaseEvent.Restored -> "restored"
      is LeaseEvent.Failed -> "failed"
    }

  private fun leaseIdOf(event: LeaseEvent): Long =
    when (event) {
      is LeaseEvent.Suspended -> event.leaseId
      is LeaseEvent.Expired -> event.leaseId
      is LeaseEvent.Restored -> event.newLeaseId
      is LeaseEvent.Failed -> event.leaseId
    }
}

/**
 * Grants a lease with [ttl], invokes [establish] to create the caller's keys bound
 * to it (synchronously — a `false` return or a throw aborts), keeps the lease
 * alive, and heals it on expiry: re-grant, re-run [establish] with the fresh lease,
 * re-register the keep-alive. On every heal, [establish] must put/CAS the keys it
 * owns under the new lease id and return `true` — or return `false` to signal that
 * ownership is gone and must not be reclaimed (emits [LeaseEvent.Failed]).
 */
fun Client.selfHealingKeepAlive(
  ttl: Duration,
  resilience: LeaseResilience = LeaseResilience.DEFAULT,
  leaseListener: LeaseListener? = null,
  rpc: RpcResilience = RpcResilience.DEFAULT,
  establish: (lease: LeaseGrantResponse) -> Boolean,
): SelfHealingKeepAlive = recipeKeepAlive(ttl, resilience, leaseListener, rpc) { lease, _ -> establish(lease) }

/**
 * [selfHealingKeepAlive] for a recipe whose [establish] makes RPCs. It is given the budget for
 * them: [rpc], and on a heal one that ends with the keep-alive, so that closing it doesn't wait.
 */
internal fun Client.recipeKeepAlive(
  ttl: Duration,
  resilience: LeaseResilience,
  leaseListener: LeaseListener?,
  rpc: RpcResilience,
  establish: (lease: LeaseGrantResponse, rpc: RpcResilience) -> Boolean,
): SelfHealingKeepAlive = SelfHealingKeepAlive(this, ttl, resilience, rpc, leaseListener, establish).also { it.start() }

/**
 * Thrown by [selfHealingKeepAlive] when the establish hook declines the lease it was
 * given on the initial call — the caller's CAS lost, so the keys bound to that lease
 * belong to somebody else and must not be reclaimed. Distinct from the plain
 * [EtcdRecipeRuntimeException] an unreachable etcd produces, so a recipe can report
 * "already taken" and "could not reach etcd" as the different failures they are.
 */
class EstablishDeclinedException(
  val leaseId: Long,
) : EtcdRecipeRuntimeException("Establish hook declined initial lease $leaseId")

/**
 * True when this failure (or any cause in its chain) is etcd's NOT_FOUND
 * "requested lease not found" — the signal that a lease is gone for good, as
 * opposed to a transient stream error jetcd retries itself. Keep-alive streams
 * surface it as jetcd's [EtcdException]; transactions and puts surface the raw
 * gRPC [io.grpc.StatusRuntimeException] instead.
 */
internal fun Throwable.isLeaseNotFound(): Boolean =
  causeChain().any { t ->
    (t is EtcdException && t.errorCode == ErrorCode.NOT_FOUND) ||
      (
        t is io.grpc.StatusRuntimeException &&
          t.status.code == io.grpc.Status.Code.NOT_FOUND &&
          t.message?.contains("lease not found") == true
      )
  }
