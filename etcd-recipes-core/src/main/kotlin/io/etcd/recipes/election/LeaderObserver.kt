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

import io.etcd.jetcd.Client
import io.etcd.jetcd.Watch
import io.etcd.jetcd.watch.WatchEvent.EventType.DELETE
import io.etcd.jetcd.watch.WatchEvent.EventType.PUT
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.WatchRecoveryEvent
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.getValue
import io.etcd.recipes.common.isRpcEnded
import io.etcd.recipes.common.watchOption
import io.etcd.recipes.common.watcher
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.atomics.AtomicReference

/**
 * Runs [receiver] with a started [LeaderObserver], closing it on exit.
 */
@JvmOverloads
fun <T> withLeaderObserver(
  client: Client,
  electionPath: String,
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  receiver: LeaderObserver.() -> T,
): T = LeaderObserver(client, electionPath, resilience).use { it.start().receiver() }

/**
 * Watches an election **without being a candidate**: exposes the current leader's
 * clientId and notifies a [LeaderListener] on each hand-off. The blocking/Java
 * counterpart to the coroutine `Client.leadershipAsFlow`. Backed by the resilient
 * watcher, so it survives etcd restarts and compaction (a hand-off missed while the
 * stream was dead is recovered by re-reading the leader key).
 *
 * Listener callbacks fire on the watch dispatcher thread and must not block for long.
 */
class LeaderObserver
@JvmOverloads
constructor(
  client: Client,
  val electionPath: String,
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
) : EtcdConnector(client, resilience) {
  init {
    require(electionPath.isNotEmpty()) { "Election path cannot be empty" }
  }

  override val exceptionContext get() = "LeaderObserver[$electionPath]"

  private val leaderKey = ElectionPaths.leaderKey(electionPath)
  private val listeners = CopyOnWriteArrayList<LeaderListener>()
  private val currentLeaderRef = AtomicReference<String?>(null)

  @Volatile
  private var watcher: Watch.Watcher? = null

  /** The current leader's clientId, or null when the election is vacant. */
  val currentLeader: String? get() = currentLeaderRef.load()

  fun addListener(listener: LeaderListener) {
    listeners += listener
  }

  fun removeListener(listener: LeaderListener) {
    listeners -= listener
  }

  /**
   * Starts observing. Throws [EtcdRecipeRuntimeException] when etcd can't be reached; the
   * observer is then still unstarted, so this can be tried again. Otherwise one-shot. A [close]
   * while this waits for etcd ends it the same way.
   */
  @Synchronized
  fun start(): LeaderObserver {
    checkCloseNotCalled()
    if (startCalled.load()) throw EtcdRecipeRuntimeException("start() already called")
    // Seed the snapshot: a listener registered before start() reads currentLeader; only
    // CHANGES (PUT/DELETE) fire callbacks, so no synthetic take/relinquish is emitted. The
    // watch starts just past the seed read, so a hand-off during setup is still delivered.
    val seed = client.getResponse(leaderKey, rpc = closableRpc)
    currentLeaderRef.store(seed.kvs.firstOrNull()?.value?.asString?.let { ElectionPaths.stripLeaderClientId(it) })
    watcher =
      withRecipeLoggingContext {
        client.watcher(
          leaderKey,
          watchOption { withRevision(seed.header.revision + 1) },
          resilience.watch,
          recoveryListener = { event -> onRecovery(event) },
          resyncWith = null,
        ) { response ->
          response.events.forEach { event ->
            when (event.eventType) {
              PUT -> setLeader(ElectionPaths.stripLeaderClientId(event.keyValue.value.asString))
              DELETE -> clearLeader()
              else -> logger.error { "Unrecognized event on $leaderKey" }
            }
          }
        }
      }
    startCalled.store(true)
    startThreadComplete.set(true)
    return this
  }

  private fun readLeader(): String? =
    client.getValue(leaderKey, closableRpc)?.asString?.let { ElectionPaths.stripLeaderClientId(it) }

  // A listener that throws from onError must not keep the others from hearing about it
  private fun notifyError(
    listener: LeaderListener,
    e: Throwable,
  ) {
    val _ = runCatching { listener.onError(e) }
  }

  @Suppress("TooGenericExceptionCaught")
  private fun setLeader(name: String) {
    currentLeaderRef.store(name)
    listeners.forEach { listener ->
      try {
        listener.takeLeadership(name)
      } catch (e: Throwable) {
        logger.error(e) { "Exception in LeaderObserver takeLeadership" }
        notifyError(listener, e)
        recordException(e)
      }
    }
  }

  @Suppress("TooGenericExceptionCaught")
  private fun clearLeader() {
    currentLeaderRef.store(null)
    listeners.forEach { listener ->
      try {
        listener.relinquishLeadership()
      } catch (e: Throwable) {
        logger.error(e) { "Exception in LeaderObserver relinquishLeadership" }
        notifyError(listener, e)
        recordException(e)
      }
    }
  }

  // A hand-off can be lost while the stream is fatally dead; re-read the leader key
  // after recovery and replay the current state. Mirrors LeaderSelector.reportLeader's
  // recovery listener: a Resubscribed that resumed at a known revision replays every
  // missed event itself, so only a resync or a resume from "now" can hide a hand-off.
  // internal (not private) so recovery handling can be unit-tested directly.
  @Suppress("TooGenericExceptionCaught")
  internal fun onRecovery(event: WatchRecoveryEvent) {
    reportRecoveryEvent(event)
    when (event) {
      is WatchRecoveryEvent.Resubscribed, is WatchRecoveryEvent.Resynced -> {
        val gapPossible = event !is WatchRecoveryEvent.Resubscribed || event.resumeRevision == 0L
        if (gapPossible) {
          val leader =
            try {
              readLeader()
            } catch (e: Throwable) {
              if (e.isRpcEnded()) return // closed meanwhile
              logger.error(e) { "Re-reading $leaderKey after watch recovery failed" }
              recordException(e)
              listeners.forEach { listener -> notifyError(listener, e) }
              return
            }
          if (leader != null) setLeader(leader) else clearLeader()
        }
      }

      is WatchRecoveryEvent.Failed -> {
        listeners.forEach { listener ->
          notifyError(listener, event.cause ?: EtcdRecipeRuntimeException("Leader watch on $electionPath abandoned"))
        }
      }

      is WatchRecoveryEvent.Suspended -> {
      }
    }
  }

  @Synchronized
  override fun doClose() {
    watcher?.close()
    watcher = null
    listeners.clear()
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
