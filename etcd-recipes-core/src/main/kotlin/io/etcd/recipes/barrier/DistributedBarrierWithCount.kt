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

package io.etcd.recipes.barrier

import com.pambrose.common.concurrent.BooleanMonitor
import com.pambrose.common.time.timeUnitToDuration
import com.pambrose.common.util.ensureSuffix
import com.pambrose.common.util.randomId
import io.etcd.jetcd.Client
import io.etcd.jetcd.lease.LeaseGrantResponse
import io.etcd.jetcd.op.CmpTarget
import io.etcd.jetcd.op.Op
import io.etcd.jetcd.options.GetOption
import io.etcd.jetcd.watch.WatchEvent.EventType.DELETE
import io.etcd.jetcd.watch.WatchEvent.EventType.PUT
import io.etcd.recipes.barrier.DistributedBarrierWithCount.Companion.defaultClientId
import io.etcd.recipes.common.DeadlinePassedException
import io.etcd.recipes.common.EstablishDeclinedException
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdRecipeException
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.MIN_RPC
import io.etcd.recipes.common.PendingClose
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.SelfHealingKeepAlive
import io.etcd.recipes.common.WatchRecoveryEvent
import io.etcd.recipes.common.WatchRecoveryListener
import io.etcd.recipes.common.appendToPath
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.closeTogether
import io.etcd.recipes.common.deadlineIn
import io.etcd.recipes.common.deleteKey
import io.etcd.recipes.common.deleteOp
import io.etcd.recipes.common.doesNotExist
import io.etcd.recipes.common.equalTo
import io.etcd.recipes.common.forCleanup
import io.etcd.recipes.common.getChildCount
import io.etcd.recipes.common.getOption
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.idempotentTransaction
import io.etcd.recipes.common.isRpcEnded
import io.etcd.recipes.common.isWaitOver
import io.etcd.recipes.common.mayHaveLostEvents
import io.etcd.recipes.common.putOption
import io.etcd.recipes.common.recheckUntilAnswered
import io.etcd.recipes.common.recipeKeepAlive
import io.etcd.recipes.common.rpcWithin
import io.etcd.recipes.common.setTo
import io.etcd.recipes.common.timeLeft
import io.etcd.recipes.common.watchOption
import io.etcd.recipes.common.withWatcher
import io.etcd.recipes.common.within
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/*
    A round is identified by /ready's createRevision: the first arrival creates /ready, and
      later ones join the round it names
    Each node creates its own subnode waiting/<round>/<token> with keepalive on it
    Each node creates a watch for DELETE on /ready and PUT on any waiter of its round
    Count the round's waiters after each PUT and, if memberCount is seen, DELETE that round's
      /ready (guarded on its createRevision) before leaving
    Leave if DELETE of /ready is seen, or /ready names a later round
*/

@JvmOverloads
fun <T> withDistributedBarrierWithCount(
  client: Client,
  barrierPath: String,
  memberCount: Int,
  leaseTtlSecs: Long = EtcdConnector.DEFAULT_TTL_SECS,
  clientId: String = defaultClientId(),
  receiver: DistributedBarrierWithCount.() -> T,
): T = DistributedBarrierWithCount(client, barrierPath, memberCount, leaseTtlSecs, clientId).use { it.receiver() }

class DistributedBarrierWithCount
@JvmOverloads
constructor(
  client: Client,
  val barrierPath: String,
  val memberCount: Int,
  val leaseTtlSecs: Long = DEFAULT_TTL_SECS,
  val clientId: String = defaultClientId(),
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
) : EtcdConnector(client, resilience) {
  private val readyPath = barrierPath.appendToPath("ready")
  private val waitingPath = barrierPath.appendToPath("waiting")

  // Cancellation hooks of the in-flight waitOnBarrier calls, so close() can unblock
  // every waiting thread (not just the latest) instead of leaving them parked. Each
  // hook marks its wait cancelled and begins to release that waiter's keep-alive and key.
  private val activeWaiters = ConcurrentHashMap.newKeySet<() -> PendingClose>()

  init {
    require(barrierPath.isNotEmpty()) { "Barrier path cannot be empty" }
    require(memberCount > 0) { "Member count must be > 0" }
  }

  override val exceptionContext get() = "DistributedBarrierWithCount[$barrierPath]"

  // Raw reads, deliberately without checkCloseNotCalled(). These run on the waiter and
  // watch-dispatcher threads, where a concurrent close() must cancel the wait rather than
  // blow it up: the waiter is between its establish CAS and the park for several RPCs, and
  // a throw there escapes waitOnBarrier instead of unparking it with a cancellation (on the
  // dispatcher thread it would kill the callback outright). close() does not close the
  // client, so these stay valid afterward. The public getter below keeps the check.
  // currentRound() is the round in progress (/ready's createRevision), or null when there is none.
  private fun currentRound(rpc: RpcResilience = resilience.rpc): Long? =
    client.getResponse(readyPath, rpc = rpc).kvs.firstOrNull()?.createRevision

  private fun roundPath(round: Long) = waitingPath.appendToPath(round.toString())

  /** The waiters registered in the round in progress; 0 when there is none. */
  val waiterCount: Long
    get() {
      checkCloseNotCalled()
      val round = currentRound() ?: return 0L
      return client.getChildCount(roundPath(round), resilience.rpc)
    }

  // Joins the round in progress, or starts one, and returns it. Retried on a transient failure,
  // unlike other transactions: a retry after an ambiguous commit finds the /ready it created and
  // joins that round (or a later one, if others have tripped it meanwhile).
  private fun joinRound(
    token: String,
    rpc: RpcResilience,
  ): Long {
    val response =
      client.idempotentTransaction(rpc, "joinBarrier($readyPath)") {
        If(readyPath.doesNotExist)
        Then(readyPath setTo token)
        Else(Op.get(readyPath.asByteSequence, GetOption.DEFAULT))
      }
    // A started round is the revision that created /ready; a joined one, /ready's createRevision
    return if (response.isSucceeded)
      response.header.revision
    else
      response.getResponses.first().kvs.first().createRevision
  }

  // Creates a wait's waiting key, bound to [lease]; whether it is there. Retried like joinRound():
  // no other wait uses that key, so one under [lease] is from an attempt that did commit.
  private fun registerWaiter(
    path: String,
    token: String,
    lease: LeaseGrantResponse,
    rpc: RpcResilience,
  ): Boolean {
    val response =
      client.idempotentTransaction(rpc, "registerWaiter($path)") {
        If(path.doesNotExist)
        Then(path.setTo(token, putOption { withLeaseId(lease.id) }))
        Else(Op.get(path.asByteSequence, GetOption.DEFAULT))
      }
    return response.isSucceeded || response.getResponses.first().kvs.any { it.lease == lease.id }
  }

  // Ends [round] by deleting its /ready. Guarded on /ready's createRevision, the delete is
  // idempotent — a retry after an ambiguous commit finds it gone and does nothing — so unlike
  // other transactions it is retried on a transient failure. False, and recorded, when it
  // can't be committed: the caller stays parked rather than leave a round that still stands.
  private fun releaseRound(
    round: Long,
    rpc: RpcResilience,
  ): Boolean =
    try {
      client.idempotentTransaction(rpc, "releaseBarrier($readyPath)") {
        If(equalTo(readyPath, CmpTarget.createRevision(round)))
        Then(deleteOp(readyPath))
      }
      true
    } catch (e: EtcdRecipeRuntimeException) {
      // An interrupted wait (a cancelled coroutine, say) ends as itself, not as a failed release,
      // and so does one that close() ended
      if (Thread.currentThread().isInterrupted || e.isRpcEnded()) throw e
      logger.warn(e) { "Couldn't release $barrierPath; its waiters stay parked" }
      recordException(EtcdRecipeRuntimeException("Couldn't release $barrierPath; its waiters stay parked", e))
      false
    }

  @Throws(InterruptedException::class, EtcdRecipeException::class)
  fun waitOnBarrier(): Boolean = waitOnBarrier(Long.MAX_VALUE.days)

  @Throws(InterruptedException::class, EtcdRecipeException::class)
  fun waitOnBarrier(
    timeout: Long,
    timeUnit: TimeUnit,
  ): Boolean = waitOnBarrier(timeUnitToDuration(timeout, timeUnit))

  /**
   * Waits until [memberCount] members are waiting; false when [timeout] elapses first, or when
   * [close] ends the wait. The timeout covers the whole call: when etcd stops answering, this
   * returns within about two seconds of it.
   */
  @Throws(InterruptedException::class, EtcdRecipeException::class)
  fun waitOnBarrier(timeout: Duration): Boolean {
    checkCloseNotCalled()
    return try {
      waitUntil(deadlineIn(timeout))
    } catch (e: EtcdRecipeRuntimeException) {
      if (!e.isWaitOver()) throw e
      logger.debug(e) { "The wait on $barrierPath ended during an RPC" }
      false
    }
  }

  @Suppress("CyclomaticComplexMethod", "LongMethod", "ThrowsCount")
  private fun waitUntil(deadline: ComparableTimeMark?): Boolean {
    val keepAliveLease = AtomicReference<SelfHealingKeepAlive?>(null)
    val keepAliveClosed = BooleanMonitor(false)
    val cancelled = BooleanMonitor(false)
    val uniqueToken = "$clientId:${randomId(TOKEN_LENGTH)}"

    // Every RPC of this wait gets what is left of its time, and ends with close()
    fun <T> bounded(call: (RpcResilience) -> T): T = rpcWithin(closableRpc, deadline, call)

    // Waiters register, and are counted, under their round: keys an earlier round hasn't
    // cleaned up yet can't trip this one
    val round = bounded { rpc -> joinRound(uniqueToken, rpc) }
    val myWaitingPath = roundPath(round).appendToPath(uniqueToken)
    val waitingPrefix = roundPath(round).ensureSuffix("/")

    fun beginCloseKeepAlive(): PendingClose {
      // Atomically claim the keep-alive client so it is closed exactly once across the
      // waiter / watch-dispatcher / close() threads: whoever exchanges the non-null ref
      // is the unique closer. Driving idempotency off the exchange (rather than a
      // check-then-act on keepAliveClosed) also closes the leak where a close() that
      // arrived before the client was assigned would flip keepAliveClosed and strand
      // the just-created client. keepAliveClosed stays purely the wait/signal flag.
      val revoke = keepAliveLease.exchange(null)?.beginClose()
      val deleteRpc = resilience.rpc.within(deadline, MIN_RPC).forCleanup(leaseTtlSecs.seconds)
      return PendingClose {
        if (revoke != null) {
          revoke.await()
          // Only matters when the revoke failed, and then only until the lease expires
          val _ = runCatching { client.deleteKey(myWaitingPath, deleteRpc) }
        }
        keepAliveClosed.set(true)
      }
    }

    fun closeKeepAlive() = beginCloseKeepAlive().await()

    fun checkWaiterCount() {
      when {
        // The round already tripped: /ready is gone, or names a later round
        bounded { rpc -> currentRound(rpc) } != round -> {
          closeKeepAlive()
        }

        // Release the round before leaving it: a tripper that left first and then failed to
        // delete /ready would strand everyone else
        bounded { rpc -> client.getChildCount(roundPath(round), rpc) } >= memberCount -> {
          if (bounded { rpc -> releaseRound(round, rpc) }) closeKeepAlive()
        }
      }
    }

    val watchFailure = AtomicReference<Throwable?>(null)

    // checkWaiterCount() off the waiter's thread, where a failed read has no caller to reach. It
    // is repeated until etcd answers: a waiter's PUT that prompted it won't come again, and a
    // recovery may have lost one.
    fun recheck(mayHaveLostEvents: Boolean = true) {
      recheckUntilAnswered(
        resilience.watch.retryPolicy,
        mayHaveLostEvents,
        waitEnded = { pause -> keepAliveClosed.waitUntilTrue(pause) },
        onFailure = { e -> recordException(e) },
        onAbandoned = { e ->
          watchFailure.store(e)
          closeKeepAlive()
        },
      ) { checkWaiterCount() }
    }

    // Register a cancellation hook so close() can unblock this waiter.
    val cancelWait: () -> PendingClose = {
      cancelled.set(true)
      beginCloseKeepAlive()
    }
    activeWaiters += cancelWait
    // close() sets closeCalled before doClose() runs the registered hooks, so a close()
    // that slipped in after the check above but before this registration is seen here.
    if (closeCalled.load()) cancelWait().await()

    try {
      // The waiting key is bound to a self-healing lease: if it expires while the
      // waiter is parked (partition longer than the TTL), the healer re-registers
      // it so the barrier can still trip. Healing stops once the barrier lifted or
      // the wait was cancelled (keepAliveClosed). A heal-time CAS loss means the
      // key unexpectedly exists — ownership is not reclaimed.
      val healer =
        try {
          withRecipeLoggingContext {
            bounded { rpc ->
              client.recipeKeepAlive(
                leaseTtlSecs.seconds,
                resilience.lease,
                leaseListener = { event -> recordLeaseEvent(event, "Waiter", barrierPath, logger) },
                rpc = rpc,
              ) { lease, hookRpc ->
                !keepAliveClosed.get() && registerWaiter(myWaitingPath, uniqueToken, lease, hookRpc)
              }
            }
          }
        } catch (e: EtcdRecipeRuntimeException) {
          // A close() that lands before the establish hook runs (during the ready CAS
          // or the lease grant) makes the hook decline: that is a cancellation, not a
          // lost CAS. The healer has already revoked its lease either way. Only a
          // declined establish is a lost CAS; any other failure (an unreachable etcd, a
          // refused grant, an interrupt) propagates as itself.
          if (cancelled.get()) return false
          if (e !is EstablishDeclinedException) throw e
          logger.debug(e) { "Waiting-path CAS lost for $myWaitingPath" }
          throw EtcdRecipeException("Failed to set waitingPath", e)
        }

      // No getValue re-read: the establish CAS already proves this client set the
      // waiting-path key (the re-read only guarded a commit-to-read race window).

      // Keep key alive (self-healing across lease expiry)
      keepAliveLease.store(healer)

      // Reconcile with a close() that may have fired before the store above: its
      // closeKeepAlive() would have found a null ref and closed nothing, stranding
      // the just-created client. onCancel sets `cancelled` before calling
      // closeKeepAlive(), so observing it here means we own closing our client.
      if (cancelled.get()) closeKeepAlive()

      checkWaiterCount()

      // Do not bother starting watcher if latch is already done
      return if (keepAliveClosed.get()) {
            // Cancellation by close() also flips keepAliveClosed; report
            // satisfied-only-when-not-cancelled.
            !cancelled.get()
          } else {
            // Watch for DELETE of /ready and PUTS on /waiters/*
            val trailingKey = barrierPath.ensureSuffix("/")
            // Anchor the prefix watch at observedRevision + 1 so a /ready DELETE or
            // waiter PUT landing in the watch-establishment window is still delivered;
            // checkWaiterCount below is then only a fast-path recheck.
            val observedRevision =
              bounded { rpc -> client.getResponse(trailingKey, getOption { isPrefix(true).withCountOnly(true) }, rpc) }
                .header
                .revision
            val watchOption =
              watchOption {
                if (observedRevision > 0L) withRevision(observedRevision + 1)
                isPrefix(true)
              }

            // A ready-key DELETE or waiter PUT can be lost while the watch stream is
            // fatally dead. After each recovery, checkWaiterCount() re-probes both
            // conditions (ready gone / member count reached) exactly like the
            // pre-park recheck below. An abandoned recovery unparks the waiter with
            // the failure recorded so the caller errors out instead of parking.
            val recoveryListener =
              WatchRecoveryListener { event ->
                withRecipeLoggingContext {
                  reportRecoveryEvent(event)
                  when (event) {
                    is WatchRecoveryEvent.Resubscribed, is WatchRecoveryEvent.Resynced -> {
                      recheck(event.mayHaveLostEvents())
                    }

                    is WatchRecoveryEvent.Failed -> {
                      val cause = event.cause
                        ?: EtcdRecipeRuntimeException("Watch on $barrierPath abandoned while waiting on barrier")
                      watchFailure.store(cause)
                      recordException(cause)
                      closeKeepAlive()
                    }

                    is WatchRecoveryEvent.Suspended -> {
                      // jetcd (transient) or the recovery loop (fatal) is already on it
                    }
                  }
                }
              }

            withRecipeLoggingContext {
              client.withWatcher(
                trailingKey,
                watchOption,
                resilience.watch,
                recoveryListener,
                resyncWith = null,
                { watchResponse ->
                  watchResponse.events
                    .forEach { watchEvent ->
                      val key = watchEvent.keyValue.key.asString
                      when {
                        key.startsWith(waitingPrefix) && watchEvent.eventType == PUT -> recheck()
                        key == readyPath && watchEvent.eventType == DELETE -> closeKeepAlive()
                      }
                    }
                },
              ) {
                val signalled =
                  try {
                    // Check one more time in case watch missed the delete just after last check
                    checkWaiterCount()
                    keepAliveClosed.waitUntilTrueWithInterruption(deadline.timeLeft())
                  } finally {
                    // Stops counting this waiter, whose key it deletes, on a timeout or a failure.
                    // It also ends a recheck still trying, so the watch can close.
                    closeKeepAlive()
                  }

                watchFailure.load()?.let { cause ->
                  throw EtcdRecipeRuntimeException("Barrier watch on $barrierPath failed while waiting", cause)
                }

                // Distinguish natural completion from cancellation.
                signalled && !cancelled.get()
              }
            }
          }
    } finally {
      activeWaiters -= cancelWait
      // Stop counting toward the barrier on ANY exit path — normal trip, timeout,
      // or an exception (e.g. a coroutine bridge cancelled the wait, interrupting a
      // blocking RPC). closeKeepAlive() is idempotent and halts the healer, so the
      // waiting key is removed (or expires at its TTL) rather than lingering as a
      // phantom participant. The deleteKey inside it is best-effort under a set
      // interrupt flag.
      closeKeepAlive()
    }
  }

  override fun doClose() {
    activeWaiters.toList().closeTogether(::recordException) { cancelWait -> cancelWait() }
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    internal fun defaultClientId() = defaultClientId(DistributedBarrierWithCount::class.simpleName!!)
  }
}
