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

package io.etcd.recipes.cache

import com.google.common.collect.Maps.newConcurrentMap
import com.pambrose.common.concurrent.BooleanMonitor
import com.pambrose.common.time.timeUnitToDuration
import com.pambrose.common.util.ensureSuffix
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.Watch
import io.etcd.jetcd.options.GetOption
import io.etcd.jetcd.watch.WatchEvent.EventType.DELETE
import io.etcd.jetcd.watch.WatchEvent.EventType.PUT
import io.etcd.jetcd.watch.WatchEvent.EventType.UNRECOGNIZED
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.CHILD_ADDED
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.CHILD_REMOVED
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.CHILD_UPDATED
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.WatchRecoveryEvent
import io.etcd.recipes.common.WatchRecoveryListener
import io.etcd.recipes.common.asPair
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.getOption
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.snapshot
import io.etcd.recipes.common.watchOption
import io.etcd.recipes.common.watcher
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@JvmOverloads
fun <T> withPathChildrenCache(
  client: Client,
  cachePath: String,
  userExecutor: Executor? = null,
  receiver: PathChildrenCache.() -> T,
): T = PathChildrenCache(client, cachePath, userExecutor).use { it.receiver() }

class PathChildrenCache
  @JvmOverloads
  constructor(
    client: Client,
    val cachePath: String,
    private val userExecutor: Executor? = null,
    resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
  ) : EtcdConnector(client, resilience) {
  // Canonical prefix for the watched key range. Every child key is stripped
  // relative to this, never cachePath.length + 1: when cachePath already ends in
  // '/', that offset over-strips by one char and corrupts every child name, so the
  // snapshot/rebuild paths would disagree with the live watcher (which already
  // strips by trailingPath.length). One field keeps all three sites in lockstep.
  private val trailingPath = cachePath.ensureSuffix("/")

  // Set up by the start worker (primed modes) or start() itself, unless doClose() got here first.
  // Its own lock, since doClose() waits for that worker while holding the monitor.
  private val watcherLock = Any()
  private var watcher: Watch.Watcher? = null // guarded by watcherLock
  private val cacheMap: ConcurrentMap<String, ByteSequence> = newConcurrentMap()
  private val listeners: MutableList<PathChildrenCacheListener> = CopyOnWriteArrayList()
  private val recoveryListeners: MutableList<WatchRecoveryListener> = CopyOnWriteArrayList()

  // Runs a primed start's load. A daemon thread: an unclosed cache mustn't keep the JVM alive.
  private val executor =
    userExecutor
      ?: Executors.newSingleThreadExecutor { r -> Thread(r, "path-children-cache-start").apply { isDaemon = true } }

  // Serializes applying watch events with applying a snapshot, and tracks the newest etcd
  // revision the map reflects, so a snapshot older than an event the watch already
  // applied is never applied over it (which could resurrect a deleted child for good).
  private val applyLock = Any()
  private var lastAppliedRevision = 0L // guarded by applyLock

  // One start(): what waitOnStartComplete() waits for. Each has its own, since a start that
  // failed can be followed by another, which a waiter of the first must not mistake for it.
  private class StartAttempt {
    val complete = BooleanMonitor(false)

    // Set before [complete]
    @Volatile
    var failure: Throwable? = null

    fun fail(cause: Throwable) {
      failure = cause
      complete.set(true)
    }
  }

  @Volatile
  private var startAttempt: StartAttempt? = null // written under the monitor

  // The primed start's worker thread while it runs, so a close() from an INITIALIZED
  // listener (which runs on it) doesn't wait on itself.
  @Volatile
  private var loaderThread: Thread? = null

  override val exceptionContext get() = "PathChildrenCache[$cachePath]"

  enum class StartMode {
    /**
     * cache will _not_ be primed. i.e. it will start empty and you will receive
     * events for all nodes added, etc., from the moment start() is called.
     */
    NORMAL,

    /**
     * rebuild() will be called before this method returns in
     * order to get an initial view of the node.
     */
    BUILD_INITIAL_CACHE,

    /**
     * After cache is primed with initial values (in the background) a
     * PathChildrenCacheEvent.Type.INITIALIZED event will be posted
     */
    POST_INITIALIZED_EVENT,
  }

  @JvmOverloads
  fun start(
    buildInitial: Boolean = false,
    waitOnStartComplete: Boolean = true,
  ): PathChildrenCache =
    start(if (buildInitial) StartMode.BUILD_INITIAL_CACHE else StartMode.NORMAL, waitOnStartComplete)

  /**
   * Starts the cache. In a primed mode ([StartMode.BUILD_INITIAL_CACHE] or
   * [StartMode.POST_INITIALIZED_EVENT]) the snapshot loads on the executor; when it can't
   * load, the cache never watches, reports [io.etcd.recipes.common.ConnectionState.LOST],
   * and fires no INITIALIZED. With [waitOnStartComplete], that failure is thrown here. A [close]
   * while etcd isn't answering ends the start, which then throws.
   *
   * [StartMode.NORMAL] makes one read, to learn the revision to watch from, whether or not
   * [waitOnStartComplete] is set. When that fails, or a primed start's executor refuses the load,
   * this throws and the cache is still unstarted.
   */
  @JvmOverloads
  @Suppress("TooGenericExceptionCaught")
  fun start(
    mode: StartMode,
    waitOnStartComplete: Boolean = true,
  ): PathChildrenCache {
    val attempt = StartAttempt()
    synchronized(this) {
      if (startCalled.load())
        throw EtcdRecipeRuntimeException("start() already called")
      checkCloseNotCalled()
      startAttempt = attempt
      startCalled.store(true)
    }

    // Outside the monitor: close() needs it, and must not wait for an etcd that doesn't answer
    try {
      launch(mode, attempt)
    } catch (e: Throwable) {
      startCalled.store(false)
      attempt.fail(e)
      throw e
    }

    // Likewise: an INITIALIZED listener may call rebuild(), clear(), or close()
    if (waitOnStartComplete)
      waitOnStartComplete()

    return this
  }

  private fun launch(
    mode: StartMode,
    attempt: StartAttempt,
  ) {
    if (mode == StartMode.NORMAL) {
      // No snapshot, just every change from now on. "Now" is the revision read here, not
      // whenever the watch goes live: a child created in between would be missed for good.
      // Every response carries it, so this asks for the least: whether one key exists.
      val now = client.getResponse(trailingPath, getOption { withCountOnly(true) }, closableRpc)
      if (!setupWatcher(now.header.revision + 1)) throw closedWhileStarting()
      attempt.complete.set(true)
    } else {
      executor.execute {
        withRecipeLoggingContext { loadDataAndStartWatcher(mode == StartMode.POST_INITIALIZED_EVENT, attempt) }
      }
    }
  }

  fun addListener(listener: PathChildrenCacheListener) {
    listeners += listener
  }

  fun removeListener(listener: PathChildrenCacheListener) {
    listeners -= listener
  }

  /**
   * Registers a listener for watch-recovery events (resubscribes after fatal stream
   * deaths, compaction resyncs, abandoned recovery).
   */
  fun addRecoveryListener(listener: WatchRecoveryListener) {
    recoveryListeners += listener
  }

  fun removeRecoveryListener(listener: WatchRecoveryListener) {
    recoveryListeners -= listener
  }

  fun clearListeners() = listeners.clear()

  // Snapshot, then watch anchored just past the snapshot's revision: the watcher receives
  // every event after the snapshot, with no overlap and no gap. INITIALIZED fires between
  // the two, carrying the snapshot, so it precedes every event the watch delivers.
  @Suppress("TooGenericExceptionCaught")
  private fun loadDataAndStartWatcher(
    postInitialized: Boolean,
    attempt: StartAttempt,
  ) {
    loaderThread = Thread.currentThread()
    try {
      val start = TimeSource.Monotonic.markNow()
      val resp = client.getResponse(trailingPath, childrenOption(), closableRpc)
      val initial = resp.kvs.map { kv -> ChildData(kv.key.asString.substring(trailingPath.length), kv.value) }
      synchronized(applyLock) {
        initial.forEach { child -> cacheMap[child.key] = child.value }
        lastAppliedRevision = resp.header.revision
      }
      resilience.metrics.recordCacheSync(cachePath, start.elapsedNow(), initial.size)

      if (postInitialized) fireInitialized(initial)
      // No watch at all after a close() from an INITIALIZED listener, or from another thread
      val _ = setupWatcher(resp.header.revision + 1)
    } catch (e: Throwable) {
      if (closableRpcs.hasEnded) {
        attempt.failure = closedWhileStarting(e)
      } else {
        logger.error(e) { "Priming $cachePath failed; the cache will not update" }
        attempt.failure = e
        recordException(e)
        reportConnectionLost()
      }
    } finally {
      attempt.complete.set(true) // first: a doClose() that finds no loader takes this to be unfinished
      loaderThread = null
    }
  }

  // One immutable snapshot, shared by every listener's INITIALIZED event.
  private fun fireInitialized(initial: List<ChildData>) {
    val event = PathChildrenCacheEvent("", PathChildrenCacheEvent.Type.INITIALIZED, null).apply {
      initialDataVal = initial
    }
    fireChildEvent(event)
  }

  // Calls no more listeners once the cache is closed: close() waits only so long for the one running
  @Suppress("TooGenericExceptionCaught")
  private fun fireChildEvent(event: PathChildrenCacheEvent) {
    listeners.asSequence().takeWhile { !isClosed }.forEach { listener ->
      try {
        listener.childEvent(event)
      } catch (e: Throwable) {
        logger.error(e) { "Exception in cacheChanged()" }
        recordException(e)
      }
    }
  }

  private fun childrenOption() =
    getOption {
      isPrefix(true)
      withSortField(GetOption.SortTarget.KEY)
    }

  // Watches from [startRevision] on. False once the cache is closed: nothing would end the watch.
  private fun setupWatcher(startRevision: Long): Boolean =
    synchronized(watcherLock) {
      val isOpen = !closeCalled.load()
      if (isOpen) watcher = watchFrom(startRevision)
      isOpen
    }

  private fun watchFrom(startRevision: Long): Watch.Watcher {
    logger.debug { "Setting up watch for $trailingPath at rev $startRevision" }
    val watchOption = watchOption { isPrefix(true).withRevision(startRevision) }
    return withRecipeLoggingContext {
      client.watcher(
        trailingPath,
        watchOption,
        resilience.watch,
        recoveryListener = { event -> onRecoveryEvent(event) },
        resyncWith = { reconcile(emitEvents = true, closableRpc) }, // close() waits for the dispatcher
      ) { watchResponse ->
        watchResponse.events
          .forEach { event ->
            val (k, v) = event.keyValue.asPair
            val stripped = k.substring(trailingPath.length)
            when (event.eventType) {
              PUT -> {
                val isAdd =
                  synchronized(applyLock) {
                    lastAppliedRevision = maxOf(lastAppliedRevision, event.keyValue.modRevision)
                    cacheMap.put(stripped, v) == null
                  }
                logger.debug { "$stripped ${if (isAdd) "added" else "updated"}" }
                fireChildEvent(PathChildrenCacheEvent(stripped, if (isAdd) CHILD_ADDED else CHILD_UPDATED, v))
              }

              DELETE -> {
                logger.debug { "$stripped deleted" }
                val prevValue =
                  synchronized(applyLock) {
                    lastAppliedRevision = maxOf(lastAppliedRevision, event.keyValue.modRevision)
                    cacheMap.remove(stripped)
                  }
                fireChildEvent(PathChildrenCacheEvent(stripped, CHILD_REMOVED, prevValue))
              }

              UNRECOGNIZED -> {
                logger.error { "Unrecognized error with $cachePath watch" }
              }

              else -> {
                logger.error { "Unknown error with $cachePath watch" }
              }
            }
          }
      }
    }
  }

  @Throws(InterruptedException::class)
  fun waitOnStartComplete(): Boolean = waitOnStartComplete(Long.MAX_VALUE.days)

  @Throws(InterruptedException::class)
  fun waitOnStartComplete(
    timeout: Long,
    timeUnit: TimeUnit,
  ): Boolean = waitOnStartComplete(timeUnitToDuration(timeout, timeUnit))

  /**
   * Waits for the start in progress to finish: a primed one has loaded its snapshot by then. Throws
   * [EtcdRecipeRuntimeException] when it failed, since the cache then never updates, or when
   * [close] ended it.
   */
  @Throws(InterruptedException::class)
  fun waitOnStartComplete(timeout: Duration): Boolean {
    checkStartCalled()
    checkCloseNotCalled()
    val attempt = checkNotNull(startAttempt) { "started without an attempt" }
    val completed = attempt.complete.waitUntilTrueWithInterruption(timeout)
    attempt.failure?.let { cause -> throw EtcdRecipeRuntimeException("Starting $cachePath failed", cause) }
    return completed
  }

  /**
   * Re-syncs the cache to etcd's current children without firing events. The live map is
   * reconciled in place (drop keys no longer present, upsert the rest), so `currentData`
   * never passes through an empty or partial state. A snapshot older than a watch event
   * already applied is re-read rather than applied, so a concurrent event is never undone.
   */
  fun rebuild() {
    reconcile(emitEvents = false, untilClosed(resilience.rpc))
  }

  // Snapshot etcd's current children, reconcile the live map in place, and return the
  // next watch anchor (snapshot revision + 1). Runs on the caller's thread for rebuild()
  // and on the watch dispatcher for a compaction resync, so it takes applyLock rather than
  // the cache monitor (which a concurrent close() may hold). A resync emits the gap's
  // changes as events, since no watch event will ever report them.
  private fun reconcile(
    emitEvents: Boolean,
    rpc: RpcResilience,
  ): Long {
    repeat(MAX_SNAPSHOT_ATTEMPTS) {
      val start = TimeSource.Monotonic.markNow()
      val resp = client.getResponse(trailingPath, childrenOption(), rpc)
      val snapshotRevision = resp.header.revision
      val fresh = resp.kvs.associate { kv -> kv.key.asString.substring(trailingPath.length) to kv.value }
      val changes =
        synchronized(applyLock) {
          // A watch event newer than this snapshot was applied meanwhile: re-read
          if (lastAppliedRevision > snapshotRevision) return@repeat
          val diff = if (emitEvents) changesTo(fresh) else emptyList()
          cacheMap.keys.retainAll(fresh.keys)
          cacheMap.putAll(fresh)
          lastAppliedRevision = snapshotRevision
          diff
        }
      resilience.metrics.recordCacheSync(cachePath, start.elapsedNow(), fresh.size)
      changes.forEach { fireChildEvent(it) }
      return snapshotRevision + 1
    }
    throw EtcdRecipeRuntimeException("Could not snapshot $cachePath at or past its applied watch events")
  }

  // The events that turn the current map into [fresh]: removals, then additions and updates.
  private fun changesTo(fresh: Map<String, ByteSequence>): List<PathChildrenCacheEvent> =
    cacheMap.filterKeys { it !in fresh }.toSortedMap().map { (k, v) -> PathChildrenCacheEvent(k, CHILD_REMOVED, v) } +
      fresh.mapNotNull { (k, v) ->
        when (cacheMap[k]) {
          null -> PathChildrenCacheEvent(k, CHILD_ADDED, v)

          v -> null

          // unchanged
          else -> PathChildrenCacheEvent(k, CHILD_UPDATED, v)
        }
      }

  @Suppress("TooGenericExceptionCaught")
  private fun onRecoveryEvent(event: WatchRecoveryEvent) {
    reportRecoveryEvent(event)
    if (event is WatchRecoveryEvent.Failed) {
      recordException(
        event.cause
          ?: EtcdRecipeRuntimeException("Watch on $cachePath abandoned; cache is no longer updating"),
      )
    }
    recoveryListeners.forEach { listener ->
      try {
        listener.onRecoveryEvent(event)
      } catch (e: Throwable) {
        logger.error(e) { "Exception in recovery listener" }
        recordException(e)
      }
    }
  }

  // For consistency with Curator
  val currentData: List<ChildData> get() = cacheMap.map { (k, v) -> ChildData(k, v) }.sortedBy { it.key }

  // For consistency with Curator

  /**
   * Returns the cached value for [childName], the child name relative to `cachePath` (the same keys
   * exposed by [currentDataAsMap]) — NOT a full path. Passing a full path such as `cachePath/k1`
   * returns `null`.
   */
  fun getCurrentData(childName: String): ByteSequence? = cacheMap[childName]

  val currentDataAsMap: Map<String, ByteSequence> get() = cacheMap.snapshot()

  fun clear() = synchronized(applyLock) { cacheMap.clear() }

  @Synchronized
  override fun doClose() {
    // A start in progress sets up no watch from here on (see setupWatcher), and close() has ended
    // its read. So there is a loader to wait for only because it may be running an INITIALIZED
    // listener, and none should run after close(). It gets as long to return as a watch callback
    // does. A close() from that listener runs on the loader itself. Without a loader (a NORMAL
    // start, or one its executor hasn't run) there are only waiters to release.
    startAttempt?.let { attempt ->
      val loader = loaderThread
      when {
        loader == null -> {
          if (!attempt.complete.get()) attempt.fail(closedWhileStarting())
        }

        loader !== Thread.currentThread() -> {
          if (!attempt.complete.waitUntilTrue(LISTENER_WAIT))
            logger.warn { "An INITIALIZED listener of $cachePath is still running after $LISTENER_WAIT" }
        }
      }
    }

    synchronized(watcherLock) { watcher.also { watcher = null } }?.close()

    listeners.clear()

    if (userExecutor == null) (executor as ExecutorService).shutdown()
  }

  private fun closedWhileStarting(cause: Throwable? = null) =
    EtcdRecipeRuntimeException("$cachePath was closed while starting", cause)

  companion object {
    private val logger = KotlinLogging.logger {}
    private const val MAX_SNAPSHOT_ATTEMPTS = 10
    private val LISTENER_WAIT = 5.seconds
  }
}
