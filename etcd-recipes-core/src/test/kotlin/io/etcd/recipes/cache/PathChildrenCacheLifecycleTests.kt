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

import io.etcd.recipes.cache.PathChildrenCache.StartMode.POST_INITIALIZED_EVENT
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.CHILD_REMOVED
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.CHILD_UPDATED
import io.etcd.recipes.cache.PathChildrenCacheEvent.Type.INITIALIZED
import io.etcd.recipes.common.ConnectionState
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.IntCodec
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.deleteKey
import io.etcd.recipes.common.finishesWithin
import io.etcd.recipes.common.inBackground
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.putValue
import io.etcd.recipes.common.urls
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * `PathChildrenCache`'s primed start and rebuild paths:
 *
 * - a primed start that can't load its snapshot fails (or reports LOST) instead of
 *   presenting a healthy, empty cache that will never update;
 * - INITIALIZED carries the snapshot and precedes every later event, with one snapshot
 *   shared by every listener;
 * - an INITIALIZED listener may call `rebuild()` or `close()` without deadlocking;
 * - `rebuild()` never resurrects a key deleted while its snapshot was in flight;
 * - a typed listener that throws, or a child that can't be decoded, doesn't keep an
 *   event from the other typed listeners;
 * - an unprimed start watches from the moment it was called, so no later child is missed;
 * - `close()` returns when the start was rejected by its executor, and when there was none, and
 *   ends a start that is stuck on an unreachable etcd or that its executor never ran;
 * - `close()` gives an INITIALIZED listener a limited time to return, and no listener is called
 *   after that;
 * - a start that fails releases the threads waiting for it.
 */
class PathChildrenCacheLifecycleTests : StringSpec() {
  private val base = "/cache/${javaClass.simpleName}"

  private fun denied() = StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("denied"))

  init {
    "a primed start that can't load its snapshot throws instead of reporting a healthy empty cache" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        PathChildrenCache(client, "$base/load-fails").use { cache ->
          client.beforeGet.store { throw denied() }
          shouldThrow<EtcdRecipeRuntimeException> { cache.start(true) }
          cache.isHealthy() shouldBe false
          cache.connectionState shouldBe ConnectionState.LOST
        }
      }
    }

    "a primed start without waiting reports LOST and fires no INITIALIZED when the load fails" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        PathChildrenCache(client, "$base/load-fails-no-wait").use { cache ->
          val events = CopyOnWriteArrayList<PathChildrenCacheEvent>()
          cache.addListener { events += it }
          client.beforeGet.store { throw denied() }
          cache.start(POST_INITIALIZED_EVENT, waitOnStartComplete = false)
          shouldThrow<EtcdRecipeRuntimeException> { cache.waitOnStartComplete(10.seconds) }
          cache.connectionState shouldBe ConnectionState.LOST
          withClue("INITIALIZED reported an empty prefix that was never loaded") { events.shouldBeEmpty() }
        }
      }
    }

    "INITIALIZED carries the snapshot and precedes every later event" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/initialized-order"
        etcd.deleteChildren(path)
        etcd.putValue("$path/x", "v1")
        val client = HookedClient(etcd)
        PathChildrenCache(client, path).use { cache ->
          val first = CopyOnWriteArrayList<PathChildrenCacheEvent>()
          val second = CopyOnWriteArrayList<PathChildrenCacheEvent>()
          cache.addListener { first += it }
          cache.addListener { second += it }
          // Once the watch is up, change x and wait for its event before start() goes on
          client.afterWatch.store {
            etcd.putValue("$path/x", "v2")
            pollUntil(10.seconds) { first.any { it.type == CHILD_UPDATED } }
          }
          cache.start(POST_INITIALIZED_EVENT)
          pollUntil(10.seconds) { first.size == 2 && second.size == 2 } shouldBe true

          first.map { it.type } shouldBe listOf(INITIALIZED, CHILD_UPDATED)
          first[0].initialData.map { it.key to it.value.asString } shouldBe listOf("x" to "v1")
          first[1].data?.asString shouldBe "v2"
          withClue("listeners received different snapshots") {
            second[0].initialData shouldBe first[0].initialData
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "an INITIALIZED listener can call rebuild() without deadlocking start()" {
      connectToEtcd(urls) { client ->
        // Not use { }: closing a deadlocked cache would block on the same monitor. A
        // deadlocked one is left to this spec's forked JVM.
        val cache = PathChildrenCache(client, "$base/rebuild-in-listener")
        val rebuilt = CountDownLatch(1)
        cache.addListener { event ->
          if (event.type == INITIALIZED) {
            cache.rebuild()
            rebuilt.countDown()
          }
        }
        thread(isDaemon = true) { runCatching { cache.start(POST_INITIALIZED_EVENT) } }
        val returned = rebuilt.await(10, TimeUnit.SECONDS)
        if (returned) cache.close()
        withClue("rebuild() inside INITIALIZED deadlocked") { returned shouldBe true }
      }
    }

    "an INITIALIZED listener can call close() without deadlocking start()" {
      connectToEtcd(urls) { client ->
        val cache = PathChildrenCache(client, "$base/close-in-listener")
        val closed = CountDownLatch(1)
        cache.addListener { event ->
          if (event.type == INITIALIZED) {
            cache.close()
            closed.countDown()
          }
        }
        val started = CountDownLatch(1)
        thread(isDaemon = true) {
          runCatching { cache.start(POST_INITIALIZED_EVENT) }
          started.countDown()
        }
        withClue("close() inside INITIALIZED deadlocked") { closed.await(10, TimeUnit.SECONDS) shouldBe true }
        withClue("start() never returned") { started.await(10, TimeUnit.SECONDS) shouldBe true }
      }
    }

    "rebuild() never resurrects a key deleted while its snapshot was in flight" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/rebuild-race"
        etcd.deleteChildren(path)
        etcd.putValue("$path/k", "v")
        val client = HookedClient(etcd)
        PathChildrenCache(client, path).use { cache ->
          val removed = CopyOnWriteArrayList<String>()
          cache.addListener { if (it.type == CHILD_REMOVED) removed += it.childName }
          cache.start(true)
          // After rebuild's snapshot is taken (with k) but before it is applied, k is
          // deleted and the watch applies the delete.
          client.afterGet.store {
            etcd.deleteKey("$path/k")
            pollUntil(10.seconds) { "k" in removed }
          }
          cache.rebuild()
          withClue("rebuild() put back a deleted key") { cache.getCurrentData("k").shouldBeNull() }
        }
        etcd.deleteChildren(path)
      }
    }

    "a throwing typed listener doesn't keep an event from the other typed listeners" {
      connectToEtcd(urls) { client ->
        val path = "$base/typed-throwing-listener"
        client.deleteChildren(path)
        TypedPathChildrenCache(client, path, IntCodec).use { cache ->
          val seen = CopyOnWriteArrayList<String>()
          cache.addListener { throw IllegalStateException("first listener fails") }
          cache.addListener { event -> seen += event.childName }
          cache.start()
          client.putValue("$path/a", "1")
          withClue("the second typed listener never saw the event") {
            pollUntil(10.seconds) { "a" in seen } shouldBe true
          }
          // The adapter rethrows after the last listener, so the failure lands just after
          pollUntil(10.seconds) { cache.untyped.exceptions.isNotEmpty() } shouldBe true
        }
        client.deleteChildren(path)
      }
    }

    "an undecodable child is left out of INITIALIZED rather than suppressing it" {
      connectToEtcd(urls) { client ->
        val path = "$base/typed-undecodable"
        client.deleteChildren(path)
        client.putValue("$path/a", "1")
        client.putValue("$path/b", "not-a-number")
        TypedPathChildrenCache(client, path, IntCodec).use { cache ->
          val initialized = CopyOnWriteArrayList<TypedPathChildrenCacheEvent<Int>>()
          cache.addListener { event -> if (event.type == INITIALIZED) initialized += event }
          cache.start(POST_INITIALIZED_EVENT)
          withClue("one undecodable child suppressed INITIALIZED") {
            pollUntil(10.seconds) { initialized.isNotEmpty() } shouldBe true
          }
          initialized.single().initialData.map { it.key to it.value } shouldBe listOf("a" to 1)
          cache.untyped.exceptions.shouldNotBeEmpty()
        }
        client.deleteChildren(path)
      }
    }

    "an unprimed start misses no child created while its watch is being set up" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/unprimed-gap"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        PathChildrenCache(client, path).use { cache ->
          client.beforeWatch.store { etcd.putValue("$path/early", "v") }
          cache.start()
          withClue("the child created before the watch went live never reached the cache") {
            pollUntil(10.seconds) { cache.getCurrentData("early") != null } shouldBe true
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "close() ends a start that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        PathChildrenCache.StartMode.entries.forEach { mode ->
          val client = HookedClient(etcd)
          client.isUnreachable.store(true)
          val cache = PathChildrenCache(client, "$base/close-while-starting-$mode")
          val events = CopyOnWriteArrayList<PathChildrenCacheEvent>()
          cache.addListener { events += it }
          val started = inBackground { cache.start(mode) }
          pollUntil(10.seconds) { client.getOptions.isNotEmpty() } shouldBe true
          val waited = inBackground { cache.waitOnStartComplete() }
          Thread.sleep(300) // let it park

          withClue("$mode: close() waited for the stuck start") {
            finishesWithin(10) { cache.close() } shouldBe true
          }
          withClue("$mode: start() or waitOnStartComplete() outlived close()") {
            pollUntil(5.seconds) { waited.isDone && started.isDone } shouldBe true
          }
          waited.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
          started.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
          withClue("$mode: a cache closed while it started is watching") { client.watchOptions.shouldBeEmpty() }
          withClue("$mode: a cache closed before it loaded fired events") { events.shouldBeEmpty() }
          withClue("$mode: ending the start was recorded as a failure") { cache.exceptions.shouldBeEmpty() }
        }
      }
    }

    "close() doesn't wait for a primed start that its executor hasn't run" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        val busy = CountDownLatch(1)
        pool.execute { busy.await() }
        val cache = PathChildrenCache(client, "$base/close-before-load", pool)
        val events = CopyOnWriteArrayList<PathChildrenCacheEvent>()
        cache.addListener { events += it }
        cache.start(POST_INITIALIZED_EVENT, waitOnStartComplete = false)
        val waited = inBackground { cache.waitOnStartComplete() }
        Thread.sleep(300) // let it park
        withClue("close() waited for a load that never ran") { finishesWithin(3) { cache.close() } shouldBe true }
        withClue("waitOnStartComplete() outlived close()") {
          pollUntil(5.seconds) { waited.isDone } shouldBe true
        }
        waited.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()

        busy.countDown() // the load runs after all
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
        withClue("a closed cache fired INITIALIZED") { events.shouldBeEmpty() }
        withClue("a closed cache is watching") { client.watchOptions.shouldBeEmpty() }
      }
    }

    "close() doesn't wait for good for an INITIALIZED listener, nor leak the watch" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        val cache = PathChildrenCache(client, "$base/slow-initialized", pool)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        cache.addListener { event ->
          if (event.type == INITIALIZED) {
            entered.countDown()
            release.await()
          }
        }
        val nextSaw = CopyOnWriteArrayList<PathChildrenCacheEvent>()
        cache.addListener { nextSaw += it }
        cache.start(POST_INITIALIZED_EVENT, waitOnStartComplete = false)
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        withClue("close() waited for good for the listener") { finishesWithin(10) { cache.close() } shouldBe true }
        release.countDown() // the load goes on to its watch
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS) shouldBe true
        withClue("a closed cache is watching") { client.watchOptions.shouldBeEmpty() }
        withClue("a closed cache called its next listener") { nextSaw.shouldBeEmpty() }
      }
    }

    "a typed cache that was closed calls none of its remaining listeners" {
      connectToEtcd(urls) { client ->
        val path = "$base/typed-close-in-listener"
        client.deleteChildren(path)
        val cache = TypedPathChildrenCache(client, path, IntCodec)
        val closed = CountDownLatch(1)
        val nextSaw = CopyOnWriteArrayList<TypedPathChildrenCacheEvent<Int>>()
        cache.addListener {
          cache.close()
          closed.countDown()
        }
        cache.addListener { nextSaw += it }
        cache.start()
        client.putValue("$path/a", "1")
        closed.await(10, TimeUnit.SECONDS) shouldBe true
        Thread.sleep(300) // time for the next listener to run
        withClue("a closed cache called its next listener") { nextSaw.shouldBeEmpty() }
        client.deleteChildren(path)
      }
    }

    "close() waits for an INITIALIZED listener that returns soon" {
      connectToEtcd(urls) { client ->
        val cache = PathChildrenCache(client, "$base/brief-initialized")
        val entered = CountDownLatch(1)
        val returned = AtomicBoolean(false)
        cache.addListener { event ->
          if (event.type == INITIALIZED) {
            entered.countDown()
            Thread.sleep(300)
            returned.store(true)
          }
        }
        cache.start(POST_INITIALIZED_EVENT, waitOnStartComplete = false)
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        cache.close()
        withClue("close() returned while a listener was still running") { returned.load() shouldBe true }
      }
    }

    "a cache closed during its unprimed start sets up no watch" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        val cache = PathChildrenCache(client, "$base/closed-mid-start")
        client.afterGet.store { finishesWithin(10) { cache.close() } shouldBe true }
        shouldThrow<EtcdRecipeRuntimeException> { cache.start() }
        withClue("a closed cache is watching") { client.watchOptions.size shouldBe 0 }
      }
    }

    "a failed unprimed start releases its waiters, and the cache can be started again" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/failed-unprimed"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        PathChildrenCache(client, path).use { cache ->
          val reading = CountDownLatch(1)
          val fail = CountDownLatch(1)
          client.beforeGet.store {
            reading.countDown()
            fail.await()
            throw denied()
          }
          val started = inBackground { cache.start() }
          reading.await(10, TimeUnit.SECONDS) shouldBe true
          val waited = inBackground { cache.waitOnStartComplete() }
          Thread.sleep(300) // let it park
          fail.countDown()
          withClue("waitOnStartComplete() stayed parked after the start it waited for failed") {
            pollUntil(10.seconds) { waited.isDone } shouldBe true
          }
          waited.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
          pollUntil(10.seconds) { started.isDone } shouldBe true
          started.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()

          cache.start()
          etcd.putValue("$path/a", "1")
          pollUntil(10.seconds) { cache.getCurrentData("a") != null } shouldBe true
          cache.waitOnStartComplete(1.seconds) shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }

    "a typed listener hears of a removal even when the last value can't be decoded" {
      connectToEtcd(urls) { client ->
        val path = "$base/typed-removal"
        client.deleteChildren(path)
        TypedPathChildrenCache(client, path, IntCodec).use { cache ->
          val seen = CopyOnWriteArrayList<TypedPathChildrenCacheEvent<Int>>()
          cache.addListener { event -> seen += event }
          cache.start()
          client.putValue("$path/a", "1")
          client.putValue("$path/a", "not-a-number") // skipped: its own value can't be decoded
          client.deleteKey("$path/a")
          withClue("the listener still believes the child exists") {
            pollUntil(10.seconds) { seen.any { it.type == CHILD_REMOVED } } shouldBe true
          }
          val removal = seen.single { it.type == CHILD_REMOVED }
          removal.childName shouldBe "a"
          removal.data.shouldBeNull()
        }
        client.deleteChildren(path)
      }
    }

    "close() returns after the start task was rejected" {
      connectToEtcd(urls) { client ->
        val pool = Executors.newSingleThreadExecutor().apply { shutdown() }
        val cache = PathChildrenCache(client, "$base/rejected-start", pool)
        shouldThrow<RejectedExecutionException> { cache.start(true) }
        withClue("close() hung after a rejected start") { finishesWithin(10) { cache.close() } shouldBe true }
      }
    }

    "closing a cache that never started does nothing" {
      connectToEtcd(urls) { client ->
        PathChildrenCache(client, "$base/unstarted").close()
        NodeCache(client, "$base/unstarted-node", IntCodec).close()
      }
    }
  }
}
