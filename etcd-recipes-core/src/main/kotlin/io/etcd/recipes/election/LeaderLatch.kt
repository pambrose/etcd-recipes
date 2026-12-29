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

package io.etcd.recipes.election

import com.pambrose.common.concurrent.BooleanMonitor
import com.pambrose.common.time.timeUnitToDuration
import io.etcd.jetcd.Client
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdConnector.Companion.DEFAULT_TTL_SECS
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.isClientClosed
import io.etcd.recipes.common.isLastingRefusal
import io.etcd.recipes.common.snapshot
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Runs [receiver] with a started [LeaderLatch], closing it (releasing candidacy) on exit.
 */
@JvmOverloads
fun <T> withLeaderLatch(
  client: Client,
  electionPath: String,
  leaseTtlSecs: Long = DEFAULT_TTL_SECS,
  clientId: String = LeaderLatch.defaultClientId(),
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  receiver: LeaderLatch.() -> T,
): T = LeaderLatch(client, electionPath, leaseTtlSecs, clientId, resilience).use { it.start().receiver() }

/**
 * A Curator-style leader latch: acquire leadership and **hold it until [close]**, unlike
 * [LeaderSelector] whose leadership lives only inside a callback. Query [hasLeadership],
 * block on [await], or register a [LeaderLatchListener].
 *
 * Internally a worker thread runs a term loop, composing a fresh [LeaderSelector] per
 * leadership term (the selector is one-shot per term), so latches and selectors
 * interoperate in the same election. If the leadership lease is lost (partition past the
 * TTL) the latch steps down, fires [LeaderLatchListener.notLeader], and re-contests.
 *
 * A term that can't start (etcd is unreachable) is retried under the `watch` retry policy of
 * the latch's [ResilienceConfig], which by default never gives up; [connectionState] is
 * SUSPENDED meanwhile. If the policy does give up, etcd refuses the latch (no permission on
 * [electionPath], say), or the client is closed, the latch has left the election for good and
 * reports LOST.
 *
 * One-shot: [start] and [close] may each be called once (unlike the reusable
 * [LeaderSelector]). A parked [await] that never gained leadership is released only by
 * interruption or its timeout — [close] does not unblock it; prefer the timed [await].
 */
class LeaderLatch
  @JvmOverloads
  constructor(
    client: Client,
    val electionPath: String,
    val leaseTtlSecs: Long = DEFAULT_TTL_SECS,
    val clientId: String = defaultClientId(),
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
    private val interruptOnLeaseLoss: Boolean = true,
    private val closeJoinTimeout: Duration = 30.seconds,
  ) : EtcdConnector(client, resilience) {
    /** [closeJoinTimeout] in [closeJoinTimeoutUnit]: the form Java can call (a Kotlin `Duration` hides the other). */
    constructor(
      client: Client,
      electionPath: String,
      leaseTtlSecs: Long,
      clientId: String,
      resilience: ResilienceConfig,
      interruptOnLeaseLoss: Boolean,
      closeJoinTimeout: Long,
      closeJoinTimeoutUnit: TimeUnit,
    ) : this(
      client,
      electionPath,
      leaseTtlSecs,
      clientId,
      resilience,
      interruptOnLeaseLoss,
      timeUnitToDuration(closeJoinTimeout, closeJoinTimeoutUnit),
    )

    init {
      require(electionPath.isNotEmpty()) { "Election path cannot be empty" }
      require(leaseTtlSecs > 0) { "Lease TTL must be > 0" }
    }

    override val exceptionContext get() = "LeaderLatch[$electionPath]"

    // Also ends a wait to retry a term
    private val closing = BooleanMonitor(false)

    // Which of its two waits the worker is in, so doClose() can end it: starting a term (then
    // the worker thread itself, to interrupt) or running one (then the term's selector, to
    // finish). The worker never holds the lock while it waits, so close() doesn't either.
    private val stateLock = Any()
    private var startingThread: Thread? = null // guarded by stateLock
    private var runningSelector: LeaderSelector? = null // likewise
    private val leadershipMonitor = BooleanMonitor(false)
    private val firstTermAttempted = BooleanMonitor(false)
    private val listeners = CopyOnWriteArrayList<LeaderLatchListener>()
    private val notifyExecutor =
      Executors.newSingleThreadExecutor { r ->
        Thread(r, "leader-latch-notify-$clientId").apply { isDaemon = true }
      }

    @Volatile
    private var worker: Thread? = null

    val hasLeadership: Boolean get() = leadershipMonitor.get()

    fun addListener(listener: LeaderLatchListener) {
      listeners += listener
    }

    fun removeListener(listener: LeaderLatchListener) {
      listeners -= listener
    }

    /**
     * Joins the election. Returns once the first candidacy is registered, or has failed to
     * register and will be retried: this doesn't throw when etcd is unreachable.
     */
    fun start(): LeaderLatch {
      checkCloseNotCalled()
      if (!startCalled.compareAndSet(false, true))
        throw EtcdRecipeRuntimeException("start() already called")
      worker =
        thread(start = true, isDaemon = true, name = "leader-latch-$clientId") {
          withRecipeLoggingContext { runTermLoop() }
        }
      // Block until the first candidacy is registered, or failed (or the worker exited early).
      firstTermAttempted.waitUntilTrue()
      return this
    }

    @Throws(InterruptedException::class)
    fun await() {
      checkStartCalled()
      leadershipMonitor.waitUntilTrueWithInterruption()
    }

    @Throws(InterruptedException::class)
    fun await(timeout: Duration): Boolean {
      checkStartCalled()
      return leadershipMonitor.waitUntilTrueWithInterruption(timeout)
    }

    @Throws(InterruptedException::class)
    fun await(
      timeout: Long,
      timeUnit: TimeUnit,
    ): Boolean = await(timeUnitToDuration(timeout, timeUnit))

    @Suppress("TooGenericExceptionCaught")
    private fun runTermLoop() {
      try {
        while (true) {
          val sel = startNextTerm() ?: return

          try {
            sel.waitUntilFinished()
          } catch (e: InterruptedException) {
            // close() interrupted us as a backstop; the loop guard below handles it.
            logger.debug(e) { "Latch worker interrupted while awaiting term end" }
          }

          runCatching { sel.close() }.onFailure { recordException(it) }

          if (closing.get()) return
          // Otherwise the term ended via step-down: loop back and re-contest with a
          // fresh selector (one selector per full term, so no tight spin).
        }
      } catch (e: Throwable) {
        recordException(e)
        // This latch is out of the election: don't go on looking healthy
        if (!closing.get()) reportConnectionLost()
      } finally {
        leadershipMonitor.set(false)
        firstTermAttempted.set(true) // never leave start() blocked if the worker died early
        startThreadComplete.set(true)
      }
    }

    // Starts the next term's candidacy, or returns null when the latch is closing. A failed
    // start is retried, paced by the watch retry policy as a selector's own election attempts
    // are: the latch's owner expects it to stay in the election through an outage. Throws the
    // last failure once the policy gives up, or when no retry could succeed: etcd refused this
    // client, or the client is closed.
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun startNextTerm(): LeaderSelector? {
      val start = TimeSource.Monotonic.markNow()
      var failures = 0
      while (true) {
        val sel = newSelector()
        val stopForwarding = forwardHealthOf(sel)
        try {
          // Each term's selector is a fresh set of streams: report their health (and
          // not a retired selector's) as the latch's own, from the start of the term.
          if (failures == 0) resetConnectionState()
          if (!startUnlessClosing(sel)) return null
          if (failures > 0) reportConnectionRestored()
          firstTermAttempted.set(true)
          return sel
        } catch (e: Throwable) {
          stopForwarding()
          val _ = runCatching { sel.close() }
          if (closing.get()) return null // close() ended it
          if (e.isClientClosed() || e.isLastingRefusal()) throw e
          failures += 1
          val delay = resilience.watch.retryPolicy.nextDelay(failures, start.elapsedNow()) ?: throw e
          logger.warn(e) { "Couldn't start a term on $electionPath; retrying in $delay" }
          recordException(e)
          reportConnectionSuspended()
          firstTermAttempted.set(true)
          if (closing.waitUntilTrueWithInterruption(delay)) return null
        }
      }
    }

    // Starts [sel], which doClose() can interrupt. False when the latch is closing: [sel] then
    // never started, or is closed again.
    private fun startUnlessClosing(sel: LeaderSelector): Boolean {
      synchronized(stateLock) {
        if (closing.get()) return false
        startingThread = Thread.currentThread()
        runningSelector = null
      }
      var started = false
      try {
        sel.start()
        started = true
      } finally {
        synchronized(stateLock) {
          startingThread = null
          if (closing.get()) {
            Thread.interrupted() // clears doClose()'s, which did its work or came as start() returned
          } else if (started) {
            runningSelector = sel
          }
        }
      }
      val wanted = !closing.get()
      if (!wanted) sel.close()
      return wanted
    }

    private fun newSelector() =
      LeaderSelector(
        client,
        electionPath,
        takeLeadershipBlock = { selector ->
          onBecameLeader()
          // Hold leadership until this term ends (close or step-down). Park on
          // waitUntilFinished, NOT waitOnLeadershipComplete — the latter's
          // checkCloseNotCalled() would throw once close() runs.
          selector.waitUntilFinished()
        },
        relinquishLeadershipBlock = { onLostLeadership() },
        leaseTtlSecs = leaseTtlSecs,
        executorService = null,
        clientId = clientId,
        resilience = resilience,
        interruptOnLeaseLoss = interruptOnLeaseLoss,
      )

    internal fun onBecameLeader() {
      leadershipMonitor.set(true)
      notifyListeners { isLeader() }
    }

    internal fun onLostLeadership() {
      leadershipMonitor.set(false)
      notifyListeners { notLeader() }
    }

    @Suppress("TooGenericExceptionCaught")
    private inline fun notifyListeners(crossinline call: LeaderLatchListener.() -> Unit) {
      val targets = listeners.snapshot()
      try {
        notifyExecutor.execute {
          withRecipeLoggingContext {
            targets.forEach { listener ->
              try {
                listener.call()
              } catch (e: Throwable) {
                logger.error(e) { "Exception in LeaderLatch listener" }
                recordException(e)
              }
            }
          }
        }
      } catch (e: RejectedExecutionException) {
        // notifyExecutor already shut down during close(); drop the notification
        logger.debug(e) { "Dropping listener notification after close()" }
      }
    }

    override fun doClose() {
      closing.set(true)
      synchronized(stateLock) {
        startingThread?.interrupt()
        runningSelector?.requestFinish() // unblocks the worker's park; the worker then closes it
      }
      worker?.let { w ->
        w.join(closeJoinTimeout.inWholeMilliseconds)
        if (w.isAlive) {
          w.interrupt() // backstop
          w.join(TimeUnit.SECONDS.toMillis(5))
          if (w.isAlive)
            recordException(EtcdRecipeRuntimeException("LeaderLatch worker did not terminate"))
        }
      }
      leadershipMonitor.set(false)
      notifyExecutor.shutdown() // graceful: a queued notLeader still runs
      val _ = runCatching { notifyExecutor.awaitTermination(5, TimeUnit.SECONDS) }
    }

    companion object {
      private val logger = KotlinLogging.logger {}

      fun defaultClientId(): String = defaultClientId(LeaderLatch::class.simpleName!!)
    }
  }
