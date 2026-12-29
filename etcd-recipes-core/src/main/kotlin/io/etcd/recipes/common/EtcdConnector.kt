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

import com.pambrose.common.concurrent.BooleanMonitor
import com.pambrose.common.util.randomId
import io.etcd.jetcd.Client
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.MDC
import java.io.Closeable
import java.util.Collections.synchronizedList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.plusAssign
import kotlin.time.ComparableTimeMark

open class EtcdConnector(
  protected val client: Client,
  protected val resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
) : Closeable {
  protected val startCalled = AtomicBoolean(false)
  protected val startThreadComplete = BooleanMonitor(false)
  protected val closeCalled = AtomicBoolean(false)
  protected val exceptionList: Lazy<MutableList<Throwable>> = lazy { synchronizedList([]) }

  internal val isClosed: Boolean get() = closeCalled.load()

  /** The RPCs that [close] ends, by running under [closableRpc]. */
  internal val closableRpcs = RpcScope()

  /**
   * This recipe's RPC budget for work that has no use once it is closed: reads, and writes that are
   * undone (by a lease's revoke) or harmless if they commit after that. [close] ends these calls
   * rather than wait for them, so anything it has to wait for (a thread it joins, a caller holding
   * this instance's monitor) must make its RPCs under this. Two kinds must not: cleanup (see
   * [RpcResilience.forCleanup]), and a write whose outcome matters once it is sent, such as a
   * queue's take, since only the wait for it ends.
   */
  internal val closableRpc: RpcResilience = resilience.rpc.until(closableRpcs)

  /**
   * [rpc] for a read that may also be made on a closed recipe: [close] ends one that is in progress,
   * as with [closableRpc], but not one that starts later.
   */
  internal fun untilClosed(rpc: RpcResilience): RpcResilience =
    if (closableRpcs.hasEnded) rpc else rpc.until(closableRpcs)

  /**
   * [call], an RPC on behalf of something bounded by [deadline], which gets what is left of its time
   * (at least [MIN_RPC]) instead of the whole budget of [closableRpc], and is for the same RPCs as
   * that. Throws [DeadlinePassedException] when it goes unanswered past the deadline: time ran out,
   * which isn't a failure.
   */
  internal inline fun <T> rpcWithin(
    deadline: ComparableTimeMark?,
    call: (RpcResilience) -> T,
  ): T =
    try {
      call(closableRpc.within(deadline, MIN_RPC))
    } catch (e: EtcdRecipeRuntimeException) {
      if (deadline.hasPassed() && e.isRetriableRpcFailure()) throw DeadlinePassedException(e)
      throw e
    }

  protected fun checkCloseNotCalled() {
    if (closeCalled.load()) throw EtcdRecipeRuntimeException("close() already called")
  }

  // Return a defensive snapshot taken under the synchronizedList's own monitor.
  // The list is appended to from background recipe threads (keep-alive onError
  // callbacks, watcher threads); synchronizedList only guards individual ops, so a
  // caller iterating the live list while a worker adds would hit a
  // ConcurrentModificationException. A bare toList() still iterates, hence the lock.
  val exceptions: List<Throwable>
    get() =
      if (exceptionList.isInitialized())
        synchronized(exceptionList.value) { exceptionList.value.toList() }
      else
        emptyList()

  val hasExceptions get() = exceptionList.isInitialized() && exceptionList.value.isNotEmpty()

  private val droppedExceptions = AtomicLong(0L)

  /**
   * How many recorded exceptions were dropped from [exceptions], which keeps only the most
   * recent [MAX_RECORDED_EXCEPTIONS] so a long-lived recipe's list can't grow without bound.
   */
  val droppedExceptionCount: Long get() = droppedExceptions.load()

  fun clearExceptions() {
    if (exceptionList.isInitialized()) exceptionList.value.clear()
  }

  private val backgroundExceptionListeners = CopyOnWriteArrayList<BackgroundExceptionListener>()

  fun addBackgroundExceptionListener(listener: BackgroundExceptionListener) {
    backgroundExceptionListeners += listener
  }

  fun removeBackgroundExceptionListener(listener: BackgroundExceptionListener) {
    backgroundExceptionListeners -= listener
  }

  /**
   * Short source hint attached to background exceptions from this connector so a shared
   * handler can attribute which recipe failed. Subclasses override it with their path /
   * clientId; the default is the recipe type name.
   */
  protected open val exceptionContext: String
    get() = this::class.simpleName ?: "EtcdConnector"

  /** Records [throwable] under this connector's [exceptionContext]. */
  protected fun recordException(throwable: Throwable) = recordException(exceptionContext, throwable)

  /**
   * Runs [body] with this recipe's identity ([exceptionContext]) in the SLF4J MDC under
   * [RECIPE_MDC_KEY], restoring any prior value afterward. Recipes wrap their background-thread
   * runnables with this so logs emitted far from the calling code still carry recipe context.
   */
  protected inline fun <T> withRecipeLoggingContext(body: () -> T): T {
    val prior = MDC.get(RECIPE_MDC_KEY)
    MDC.put(RECIPE_MDC_KEY, exceptionContext)
    return try {
      body()
    } finally {
      if (prior == null) MDC.remove(RECIPE_MDC_KEY) else MDC.put(RECIPE_MDC_KEY, prior)
    }
  }

  /**
   * The single sink for background failures: records [throwable] in [exceptions] (keeping the
   * most recent [MAX_RECORDED_EXCEPTIONS]) and pushes it to every [BackgroundExceptionListener]
   * with a short source [context], on this connector's notifier thread. Recipes call this
   * instead of appending to the exception list directly. It never blocks, so it is safe from
   * any thread, including jetcd's. A listener that throws is logged and dropped — never
   * re-recorded — so notification cannot recurse. An RPC that [close] ended is no failure, and
   * isn't recorded.
   */
  @Suppress("TooGenericExceptionCaught")
  protected fun recordException(
    context: String,
    throwable: Throwable,
  ) {
    if (throwable.isRpcEnded()) return
    val list = exceptionList.value
    synchronized(list) {
      if (list.size >= MAX_RECORDED_EXCEPTIONS) {
        list.removeAt(0)
        droppedExceptions += 1L
      }
      list += throwable
    }
    // The listeners registered when it was reported get it, even one removed before delivery
    val targets = backgroundExceptionListeners.snapshot()
    if (targets.isEmpty()) return
    notifyAsync {
      targets.forEach { listener ->
        try {
          listener.onException(context, throwable)
        } catch (e: Throwable) {
          logger.error(e) { "Background-exception listener threw while handling [$context]" }
        }
      }
    }
  }

  // Listener callbacks run here, one at a time, in the order they were reported: never on the
  // reporting thread, which can be jetcd's event loop (lease keep-alive callbacks), where a
  // listener that blocks or makes an RPC would stall every lease and watch on the client.
  // Never shut down, since a restarted recipe needs it again (see notifierOpen); its thread
  // ends by itself when idle.
  private val notifier by lazy {
    ThreadPoolExecutor(1, 1, NOTIFIER_IDLE_SECS, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
      Thread(runnable, "etcd-recipe-notifier").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
  }

  // False from the end of close() until a reusable recipe's next start
  private val notifierOpen = AtomicBoolean(true)

  /**
   * Runs [task] on this connector's notifier thread, after everything queued before it. Recipes
   * use it for user callbacks fired from a thread that must not block (a lost lock's listeners
   * and interrupt run from jetcd's lease callback). A task queued after [close] is dropped.
   */
  protected fun notifyAsync(task: () -> Unit) {
    if (notifierOpen.load())
      notifier.execute { withRecipeLoggingContext(task) }
    else
      logger.debug { "Notification dropped: $exceptionContext is closed" }
  }

  protected fun checkStartCalled() {
    if (!startCalled.load()) throw EtcdRecipeRuntimeException("start() not called")
  }

  private val connectionStateRef = AtomicReference(ConnectionState.CONNECTED)
  private val connectionStateListeners = CopyOnWriteArrayList<ConnectionStateListener>()

  // Serializes a state change with queuing its notification, so listeners see changes in the
  // order they happened. Also guards goneForGood.
  private val transitionLock = Any()

  // What is lost, whatever the streams report: this connector's streams that are gone for good
  // (watch recovery or lease healing abandoned, or a failed start), those of one it mirrors
  // (forwardHealthOf), and what reportLost() was told of. While there is any, the state stays
  // LOST: a later RECONNECTED from a healthy stream would otherwise mask it.
  private val goneForGood = mutableListOf<Any>()

  /** Whether this connector reported a LOST that its streams' events don't clear. */
  internal val isLostForGood: Boolean get() = synchronized(transitionLock) { goneForGood.isNotEmpty() }

  /**
   * Coarse connection health, derived passively from the watch-recovery and lease
   * events this connector's own streams report — see [ConnectionState].
   */
  val connectionState: ConnectionState get() = connectionStateRef.load()

  fun addConnectionStateListener(listener: ConnectionStateListener) {
    connectionStateListeners += listener
  }

  fun removeConnectionStateListener(listener: ConnectionStateListener) {
    connectionStateListeners -= listener
  }

  /** Recipes feed their watch-recovery events here to drive [connectionState]. */
  protected fun reportRecoveryEvent(event: WatchRecoveryEvent) {
    when (event) {
      is WatchRecoveryEvent.Suspended -> transitionTo(ConnectionState.SUSPENDED)
      is WatchRecoveryEvent.Resubscribed -> transitionTo(ConnectionState.RECONNECTED)
      is WatchRecoveryEvent.Resynced -> transitionTo(ConnectionState.RECONNECTED)
      is WatchRecoveryEvent.Failed -> transitionTo(ConnectionState.LOST, forGood = true)
    }
  }

  /**
   * Returns [connectionState] to [ConnectionState.CONNECTED] when a reusable recipe starts a
   * new cycle, so it does not report the previous cycle's LOST (even one that was otherwise
   * permanent). Listeners see the transition, and are notified again if [close] ended the
   * previous cycle.
   */
  protected fun resetConnectionState() {
    notifierOpen.store(true)
    synchronized(transitionLock) {
      goneForGood.clear()
      transitionTo(ConnectionState.CONNECTED)
    }
  }

  /**
   * Undoes [close] for a reusable recipe's next start, which must hold what serializes its starts.
   * It holds the monitor, as [close] does while it closes this, so that neither undoes half of the
   * other. A start with state of its own to reset, which [doClose] sets, must do so under it too.
   */
  @Synchronized
  internal fun reopen() {
    closeCalled.store(false)
    closableRpcs.reopen()
    resetConnectionState()
  }

  /**
   * Reports [ConnectionState.LOST] for a recipe that can no longer track etcd for a reason
   * no watch or lease event carries, such as a start that failed before its watch existed.
   * Like an abandoned stream, it lasts until the recipe restarts.
   */
  protected fun reportConnectionLost() = transitionTo(ConnectionState.LOST, forGood = true)

  /**
   * For a recipe that replaced or gave up one of its streams without a restart: the state is now
   * [remaining], that of its other streams, even if it was a permanent LOST. The recipe must not
   * call this while another of them is gone for good.
   */
  internal fun reportStreamRetired(remaining: ConnectionState) {
    synchronized(transitionLock) {
      goneForGood.removeIf { it === this }
      if (connectionState != ConnectionState.CONNECTED) transitionTo(remaining)
    }
  }

  /**
   * Reports [ConnectionState.LOST] for [what] this recipe can't do without (etcd refuses its
   * writes, say) while its streams are healthy. It lasts until [reportRegained], or a restart.
   */
  internal fun reportLost(what: Any) = transitionTo(ConnectionState.LOST, forGood = true, source = what)

  /** Ends the loss of [what], if [reportLost] reported it. */
  internal fun reportRegained(what: Any) {
    synchronized(transitionLock) {
      if (goneForGood.removeIf { it === what }) transitionTo(ConnectionState.RECONNECTED)
    }
  }

  /** Reports [ConnectionState.SUSPENDED] for trouble that no watch or lease event carries, and that may pass. */
  internal fun reportConnectionSuspended() = transitionTo(ConnectionState.SUSPENDED)

  /** Reports that the trouble behind [reportConnectionSuspended] is over. */
  internal fun reportConnectionRestored() = transitionTo(ConnectionState.RECONNECTED)

  /**
   * For a recipe built from other recipes: mirrors [inner]'s recorded failures and connection
   * state into this connector, including a LOST that is permanent, until [inner] itself reports
   * that it is over. Returns the handle that stops forwarding (call it when [inner] is retired).
   * It also ends a permanent LOST of [inner]'s, which nothing else would, and leaves it to the
   * recipe to report the state it is in without [inner].
   */
  protected fun forwardHealthOf(inner: EtcdConnector): () -> Unit {
    var retired = false // guarded by transitionLock
    val exceptionListener = BackgroundExceptionListener { context, throwable -> recordException(context, throwable) }
    val stateListener =
      ConnectionStateListener { newState, _ ->
        val forGood = newState == ConnectionState.LOST && inner.isLostForGood
        synchronized(transitionLock) {
          // One that was still queued on inner's notifier when it was retired
          if (retired) return@ConnectionStateListener
          // inner reports nothing else while it is lost for good, so this ends that loss
          if (!forGood) goneForGood.removeIf { it === inner }
          transitionTo(newState, forGood, inner)
        }
      }
    inner.addBackgroundExceptionListener(exceptionListener)
    inner.addConnectionStateListener(stateListener)
    return {
      inner.removeBackgroundExceptionListener(exceptionListener)
      inner.removeConnectionStateListener(stateListener)
      synchronized(transitionLock) {
        retired = true
        goneForGood.removeIf { it === inner }
      }
    }
  }

  /** Recipes feed their lease events here to drive [connectionState]. */
  protected fun reportLeaseEvent(event: LeaseEvent) {
    when (event) {
      is LeaseEvent.Suspended -> transitionTo(ConnectionState.SUSPENDED)
      is LeaseEvent.Expired -> transitionTo(ConnectionState.LOST)
      is LeaseEvent.Restored -> transitionTo(ConnectionState.RECONNECTED)
      is LeaseEvent.Failed -> transitionTo(ConnectionState.LOST, forGood = true)
    }
  }

  /**
   * [reportLeaseEvent] for a self-healing lease, plus its trouble on [exceptions] and its heals
   * in [recipeLogger]. [kind] and [target] name the lease in the messages.
   */
  internal fun recordLeaseEvent(
    event: LeaseEvent,
    kind: String,
    target: String,
    recipeLogger: KLogger,
  ) {
    withRecipeLoggingContext {
      reportLeaseEvent(event)
      when (event) {
        is LeaseEvent.Suspended -> {
          recordException(event.cause)
        }

        is LeaseEvent.Expired -> {
          recordException(event.cause ?: EtcdRecipeRuntimeException("$kind lease for $target expired; healing"))
        }

        is LeaseEvent.Failed -> {
          recordException(event.cause ?: EtcdRecipeRuntimeException("$kind lease healing for $target abandoned"))
        }

        is LeaseEvent.Restored -> {
          recipeLogger.info { "$kind lease for $target healed: ${event.oldLeaseId} -> ${event.newLeaseId}" }
        }
      }
    }
  }

  @Suppress("TooGenericExceptionCaught")
  private fun transitionTo(
    newState: ConnectionState,
    forGood: Boolean = false,
    source: Any = this,
  ) {
    // Change and queue the notification under one lock, so listeners (on the notifier thread)
    // see changes in the order they happened. Equal states are dropped, so repeated Suspended
    // reports during one outage notify once. A permanent LOST blocks every other change.
    synchronized(transitionLock) {
      val stuck = goneForGood.isNotEmpty()
      if (forGood && goneForGood.none { it === source }) goneForGood += source
      if (stuck) return
      val previous = connectionStateRef.exchange(newState)
      // The listeners registered when the state changed get it, even one removed before delivery
      val targets = connectionStateListeners.snapshot()
      if (previous != newState && targets.isNotEmpty()) {
        notifyAsync {
          targets.forEach { listener ->
            try {
              listener.stateChanged(newState, previous)
            } catch (e: Throwable) {
              recordException("connection-state-listener", e)
            }
          }
        }
      }
    }
  }

  /**
   * Passive health: healthy unless a lease expired or a watcher was abandoned
   * ([connectionState] == [ConnectionState.LOST]), or this connector is closed. Derived from
   * events the recipes already observe — no RPC. For an active check use [ping].
   */
  fun isHealthy(): Boolean = connectionState != ConnectionState.LOST && !closeCalled.load()

  /**
   * Active reachability probe: a bounded, non-mutating count-only GET against etcd, through
   * the same retry/timeout funnel as every other RPC. Returns false instead of throwing when
   * etcd cannot be reached within the RPC timeout.
   */
  fun ping(): Boolean = ping(RpcResilience.PROBE.withMetrics(resilience.metrics))

  /** [ping] under [rpc] rather than the default single short attempt ([RpcResilience.PROBE]). */
  fun ping(rpc: RpcResilience): Boolean = client.ping(rpc)

  // Template-method close: idempotency is enforced here so subclasses cannot
  // forget to guard against double-close. Subclasses override doClose() for
  // their cleanup. The monitor preserves mutual exclusion with their @Synchronized
  // methods. Ending the RPCs comes before it: a method stuck in one may hold it. It is repeated
  // under it, since a reusable recipe may have started again in between (see reopen).
  final override fun close() {
    closableRpcs.end()
    closeOnce()
  }

  @Synchronized
  private fun closeOnce() {
    if (!closeCalled.compareAndSet(false, true)) return
    closableRpcs.end()
    try {
      doClose()
    } finally {
      // Notifications already queued (including doClose()'s own) still run; later ones drop
      notifierOpen.store(false)
    }
  }

  protected open fun doClose() {}

  /**
   * Closes all of these at the same time: every [begin] sends its requests before the first answer
   * is awaited. Each wait is limited to the TTL of the lease it gives up, so with an etcd that
   * doesn't answer they take about one TTL in all. One that fails is recorded, and doesn't keep the
   * rest from being closed.
   */
  internal fun <T> Collection<T>.closeTogether(begin: (T) -> PendingClose) {
    val pending = mapNotNull { item -> runCatching { begin(item) }.onFailure(::recordException).getOrNull() }
    pending.forEach { close -> runCatching { close.await() }.onFailure(::recordException) }
  }

  companion object {
    private val logger = KotlinLogging.logger {}
    internal const val TOKEN_LENGTH = 7
    private const val NOTIFIER_IDLE_SECS = 10L

    /** How many exceptions [exceptions] keeps; older ones count in [droppedExceptionCount]. */
    const val MAX_RECORDED_EXCEPTIONS = 100
    internal const val DEFAULT_TTL_SECS = 2L

    /** SLF4J MDC key under which [withRecipeLoggingContext] publishes the recipe's identity. */
    const val RECIPE_MDC_KEY = "etcd.recipe"

    internal fun defaultClientId(prefix: String) = "$prefix:${randomId(TOKEN_LENGTH)}"
  }
}
