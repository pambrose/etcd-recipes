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

import io.etcd.recipes.barrier.DistributedBarrier
import io.etcd.recipes.barrier.DistributedBarrierWithCount
import io.etcd.recipes.cache.NodeCache
import io.etcd.recipes.cache.PathChildrenCache
import io.etcd.recipes.counter.DistributedAtomicLong
import io.etcd.recipes.discovery.ServiceCache
import io.etcd.recipes.discovery.ServiceDiscovery
import io.etcd.recipes.discovery.ServiceInstance
import io.etcd.recipes.discovery.ServiceProvider
import io.etcd.recipes.discovery.ServiceRegistry
import io.etcd.recipes.election.LeaderObserver
import io.etcd.recipes.keyvalue.TransientKeyValue
import io.etcd.recipes.lock.DistributedMutex
import io.etcd.recipes.lock.DistributedReadWriteLock
import io.etcd.recipes.lock.DistributedSemaphore
import io.etcd.recipes.queue.DistributedPriorityQueue
import io.etcd.recipes.queue.DistributedQueue
import io.etcd.recipes.queue.DistributedWorkQueue
import io.etcd.recipes.queue.WorkQueueConfig
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `close()` while etcd is unreachable:
 *
 * - it ends a call that is stuck in an RPC, rather than wait for the monitor that call holds or
 *   leave its thread stuck until the retries run out (about two and a half minutes with the default
 *   budget);
 * - it doesn't end a write whose outcome matters once it is sent, such as a queue's take;
 * - what it has to give up in etcd takes one lease TTL in all, not one for each registration,
 *   waiter, or hold.
 */
class OutageCloseTests : StringSpec() {
  private val base = "/common/${javaClass.simpleName}"

  // A recipe, a call on it, and the jetcd call from which etcd doesn't answer that call
  private class StuckCall(
    val recipe: EtcdConnector,
    val from: AtomicReference<(() -> Unit)?>,
    val call: () -> Any?,
  )

  private val stuckCalls =
    mapOf<String, (HookedClient, String) -> StuckCall>(
      "a registration that is granting its lease" to { client, path ->
        val registry = ServiceRegistry(client, path)
        StuckCall(registry, client.beforeLeaseGrant) { registry.registerService(ServiceInstance("svc", "{}")) }
      },
      "a registration that is writing its key" to { client, path ->
        val registry = ServiceRegistry(client, path)
        StuckCall(registry, client.beforeTxn) { registry.registerService(ServiceInstance("svc", "{}")) }
      },
      "a registration through ServiceDiscovery" to { client, path ->
        val discovery = ServiceDiscovery(client, path)
        StuckCall(discovery, client.beforeTxn) { discovery.registerService(ServiceInstance("svc", "{}")) }
      },
      "a service update" to { client, path ->
        val registry = ServiceRegistry(client, path)
        val service = ServiceInstance("svc", "{}").also { registry.registerService(it) }
        StuckCall(registry, client.beforeTxn) { registry.updateService(service) }
      },
      "queryForNames()" to { client, path ->
        val discovery = ServiceDiscovery(client, path)
        StuckCall(discovery, client.beforeGet) { discovery.queryForNames() }
      },
      "queryForInstances()" to { client, path ->
        val discovery = ServiceDiscovery(client, path)
        StuckCall(discovery, client.beforeGet) { discovery.queryForInstances("svc") }
      },
      "queryForInstance()" to { client, path ->
        val discovery = ServiceDiscovery(client, path)
        StuckCall(discovery, client.beforeGet) { discovery.queryForInstance("svc", "id") }
      },
      "a setBarrier() that is reading the barrier" to { client, path ->
        val barrier = DistributedBarrier(client, "$path/barrier")
        StuckCall(barrier, client.beforeGet) { barrier.setBarrier() }
      },
      "a setBarrier() that is granting its lease" to { client, path ->
        val barrier = DistributedBarrier(client, "$path/barrier")
        StuckCall(barrier, client.beforeLeaseGrant) { barrier.setBarrier() }
      },
      "a setBarrier() that is writing its key" to { client, path ->
        val barrier = DistributedBarrier(client, "$path/barrier")
        StuckCall(barrier, client.beforeTxn) { barrier.setBarrier() }
      },
      "a removeBarrier()" to { client, path ->
        val barrier = DistributedBarrier(client, "$path/barrier")
        barrier.setBarrier() shouldBe true
        StuckCall(barrier, client.beforeDelete) { barrier.removeBarrier() }
      },
      "a TransientKeyValue's start() that is granting its lease" to { client, path ->
        val transientKey = TransientKeyValue(client, "$path/key", "value", autoStart = false)
        StuckCall(transientKey, client.beforeLeaseGrant) { transientKey.start() }
      },
      "a NodeCache's start()" to { client, path ->
        val cache = NodeCache(client, "$path/key", StringCodec)
        StuckCall(cache, client.beforeGet) { cache.start() }
      },
      "a ServiceCache's start()" to { client, path ->
        val cache = ServiceCache(client, "$path/names", "svc")
        StuckCall(cache, client.beforeGet) { cache.start() }
      },
      "a ServiceProvider's start()" to { client, path ->
        val provider = ServiceProvider(client, "$path/names", "svc")
        StuckCall(provider, client.beforeGet) { provider.start() }
      },
      "the start() of a provider that its ServiceDiscovery closes" to { client, path ->
        val discovery = ServiceDiscovery(client, path)
        val provider = discovery.serviceProvider("svc")
        StuckCall(discovery, client.beforeGet) { provider.start() }
      },
      "a LeaderObserver's start()" to { client, path ->
        val observer = LeaderObserver(client, path)
        StuckCall(observer, client.beforeGet) { observer.start() }
      },
      "a mutex's lock() that is granting its lease" to { client, path ->
        val mutex = DistributedMutex(client, path, LOCK_TTL_SECS)
        StuckCall(mutex, client.beforeLeaseGrant) { mutex.lock() }
      },
      "a mutex's tryLock()" to { client, path ->
        val mutex = DistributedMutex(client, path, LOCK_TTL_SECS)
        StuckCall(mutex, client.beforeLeaseGrant) { mutex.tryLock(1.minutes) }
      },
      "a mutex's isLocked" to { client, path ->
        val mutex = DistributedMutex(client, path, LOCK_TTL_SECS)
        StuckCall(mutex, client.beforeGet) { mutex.isLocked }
      },
      "a read lock's lock() that is granting its lease" to { client, path ->
        val rwLock = DistributedReadWriteLock(client, path, LOCK_TTL_SECS)
        StuckCall(rwLock, client.beforeLeaseGrant) { rwLock.readLock.lock() }
      },
      "a write lock's lock() that is writing its entry" to { client, path ->
        val rwLock = DistributedReadWriteLock(client, path, LOCK_TTL_SECS)
        StuckCall(rwLock, client.beforeTxn) { rwLock.writeLock.lock() }
      },
      "a write lock's lock() that is reading its place in line" to { client, path ->
        val rwLock = DistributedReadWriteLock(client, path, LOCK_TTL_SECS)
        StuckCall(rwLock, client.beforeGet) { rwLock.writeLock.lock() }
      },
      "a write lock's lock() that is checking on the reader ahead of it" to { client, path ->
        val rwLock = DistributedReadWriteLock(client, path, LOCK_TTL_SECS)
        rwLock.readLock.lock()
        StuckCall(rwLock, client.afterWatch) { rwLock.writeLock.lock() }
      },
      "a write lock's isLocked" to { client, path ->
        val rwLock = DistributedReadWriteLock(client, path, LOCK_TTL_SECS)
        StuckCall(rwLock, client.beforeGet) { rwLock.writeLock.isLocked }
      },
      "a semaphore's first acquire() that is checking the permit count" to { client, path ->
        val semaphore = DistributedSemaphore(client, path, 1, LOCK_TTL_SECS)
        StuckCall(semaphore, client.beforeTxn) { semaphore.acquire() }
      },
      "a semaphore's acquire() that is granting its lease" to { client, path ->
        val semaphore = DistributedSemaphore(client, path, 1, LOCK_TTL_SECS)
        StuckCall(semaphore, client.beforeLeaseGrant) { semaphore.acquire() }
      },
      "a semaphore's acquire() that is writing its entry" to { client, path ->
        val semaphore = DistributedSemaphore(client, path, 1, LOCK_TTL_SECS)
        semaphore.availablePermits() shouldBe 1 // which checks the permit count
        StuckCall(semaphore, client.beforeTxn) { semaphore.acquire() }
      },
      "a semaphore's acquire() that is reading its place in line" to { client, path ->
        val semaphore = DistributedSemaphore(client, path, 1, LOCK_TTL_SECS)
        StuckCall(semaphore, client.beforeGet) { semaphore.acquire() }
      },
      "a semaphore's availablePermits()" to { client, path ->
        val semaphore = DistributedSemaphore(client, path, 1, LOCK_TTL_SECS)
        StuckCall(semaphore, client.beforeGet) { semaphore.availablePermits() }
      },
      "a queue's dequeue()" to { client, path ->
        val queue = DistributedQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.dequeue() }
      },
      "a queue's dequeue() that is looking again as it starts to wait" to { client, path ->
        val queue = DistributedQueue(client, path)
        StuckCall(queue, client.afterWatch) { queue.dequeue() }
      },
      "a queue's poll()" to { client, path ->
        val queue = DistributedQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.poll(1.minutes) }
      },
      "a queue's size" to { client, path ->
        val queue = DistributedQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.size }
      },
      "a priority queue's tryDequeue()" to { client, path ->
        val queue = DistributedPriorityQueue(client, path, minimumWaitTime = 0.milliseconds)
        StuckCall(queue, client.beforeGet) { queue.tryDequeue() }
      },
      "a priority queue's enqueue() that is choosing its key" to { client, path ->
        val queue = DistributedPriorityQueue(client, path, minimumWaitTime = 0.milliseconds)
        StuckCall(queue, client.beforeGet) { queue.enqueue("job", 1) }
      },
      "a work queue's receive()" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.receive() }
      },
      "a work queue's receive() that is looking again as it starts to wait" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.afterWatch) { queue.receive() }
      },
      "a work queue's receive() that is granting its lease" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        queue.enqueue("job")
        StuckCall(queue, client.beforeLeaseGrant) { queue.receive() }
      },
      "a receive() that is moving a delayed item to the queue" to { client, path ->
        client.putValue("$path/delayed/0-job", "job")
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeTxn) { queue.receive() }
      },
      "a receive() that is reclaiming an orphan" to { client, path ->
        client.putValue("$path/claimed/job", "job")
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeTxn) { queue.receive() }
      },
      "a receive() that is dead-lettering an item" to { client, path ->
        client.putValue("$path/items/job", "job")
        client.putValue("$path/attempts/job", WorkQueueConfig().maxDeliveries)
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeTxn) { queue.receive() }
      },
      "a work queue's deadLetters()" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.deadLetters() }
      },
      "a work queue's requeueDeadLetter()" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.requeueDeadLetter("id") }
      },
      "a work queue's purgeDeadLetter()" to { client, path ->
        val queue = DistributedWorkQueue(client, path)
        StuckCall(queue, client.beforeGet) { queue.purgeDeadLetter("id") }
      },
      "a counter's get()" to { client, path ->
        val counter = DistributedAtomicLong(client, path).start()
        StuckCall(counter, client.beforeGet) { counter.get() }
      },
      "a counter's first get(), which creates it" to { client, path ->
        val counter = DistributedAtomicLong(client, path)
        StuckCall(counter, client.beforeTxn) { counter.get() }
      },
      "a counter's increment() that is reading it" to { client, path ->
        val counter = DistributedAtomicLong(client, path).start()
        StuckCall(counter, client.beforeGet) { counter.increment() }
      },
      "a counted barrier's waiterCount" to { client, path ->
        val barrier = DistributedBarrierWithCount(client, path, memberCount = 2)
        StuckCall(barrier, client.beforeGet) { barrier.waiterCount }
      },
      "the getAllInstances() of a provider that wasn't started" to { client, path ->
        val provider = ServiceProvider(client, "$path/names", "svc")
        StuckCall(provider, client.beforeGet) { provider.getAllInstances() }
      },
      "a PathChildrenCache's rebuild()" to { client, path ->
        val cache = PathChildrenCache(client, path).start(buildInitial = true)
        StuckCall(cache, client.beforeGet) { cache.rebuild() }
      },
    )

  // Calls that have sent a write etcd may still apply, whose caller has to learn whether it did
  private val sentWrites =
    mapOf<String, (HookedClient, String) -> StuckCall>(
      "a queue's take" to { client, path ->
        val queue = DistributedQueue(client, path, SHORT_RPCS)
        queue.enqueue("job")
        StuckCall(queue, client.beforeTxn) { queue.dequeue() }
      },
      "a queue's enqueue()" to { client, path ->
        val queue = DistributedQueue(client, path, SHORT_RPCS)
        StuckCall(queue, client.beforeTxn) { queue.enqueue("job") }
      },
      "a priority queue's enqueue()" to { client, path ->
        val queue = DistributedPriorityQueue(client, path, minimumWaitTime = 0.milliseconds, resilience = SHORT_RPCS)
        StuckCall(queue, client.beforeTxn) { queue.enqueue("job", 1) }
      },
      "a work queue's claim" to { client, path ->
        val queue = DistributedWorkQueue(client, path, SHORT_CLAIMS, SHORT_RPCS)
        queue.enqueue("job")
        StuckCall(queue, client.beforeTxn) { queue.receive() }
      },
      "a work item's ack()" to { client, path ->
        val queue = DistributedWorkQueue(client, path, SHORT_CLAIMS, SHORT_RPCS)
        queue.enqueue("job")
        val item = queue.receive(10.seconds).shouldNotBeNull()
        StuckCall(queue, client.beforeTxn) { item.ack() }
      },
      "a counter's update" to { client, path ->
        val counter = DistributedAtomicLong(client, path, resilience = SHORT_RPCS).start()
        StuckCall(counter, client.beforeTxn) { counter.increment() }
      },
    )

  private class Holder(
    val name: String,
    val path: String,
    val client: HookedClient,
    val recipe: EtcdConnector,
  )

  // A recipe that holds HOLDS things in etcd, each bound to a lease of TTL_SECS
  private val holders =
    mapOf<String, (HookedClient, String) -> EtcdConnector>(
      "a registry's registrations" to { client, path ->
        ServiceRegistry(client, path, leaseTtlSecs = TTL_SECS).also { registry ->
          repeat(HOLDS) { registry.registerService(ServiceInstance("svc", "{}")) }
        }
      },
      "a counted barrier's waiters" to { client, path ->
        DistributedBarrierWithCount(client, path, memberCount = HOLDS + 1, leaseTtlSecs = TTL_SECS).also { barrier ->
          repeat(HOLDS) { inBackground { barrier.waitOnBarrier() } }
          pollUntil(10.seconds) { barrier.waiterCount == HOLDS.toLong() } shouldBe true
        }
      },
      "a read-write lock's readers" to { client, path ->
        DistributedReadWriteLock(client, path, leaseTtlSecs = TTL_SECS).also { rwLock ->
          blockingThreads(HOLDS, 10.seconds) { rwLock.readLock.lock() }
        }
      },
      "a semaphore's permits" to { client, path ->
        DistributedSemaphore(client, path, HOLDS, leaseTtlSecs = TTL_SECS).also { semaphore ->
          repeat(HOLDS) { semaphore.acquire() }
        }
      },
    )

  init {
    stuckCalls.entries.forEachIndexed { index, (name, prepare) ->
      "close() ends $name when etcd is unreachable" {
        connectToEtcd(urls) { etcd ->
          val path = "$base/stuck-$index"
          etcd.deleteChildren(path)
          val client = HookedClient(etcd)
          val stuckCall = prepare(client, path)
          val stuck = client.unreachableFrom(stuckCall.from)
          val outcome = inBackground(stuckCall.call)
          stuck.awaitOrFail(10.seconds, name)
          Thread.sleep(200) // let the call go unanswered
          withClue("close() waited for it") { finishesWithin(10) { stuckCall.recipe.close() } shouldBe true }
          withClue("it outlived close()") { pollUntil(5.seconds) { outcome.isDone } shouldBe true }
          val failure = outcome.get().exceptionOrNull()
          withClue("it ended with ${outcome.get()}") {
            (failure is EtcdRecipeRuntimeException || failure is EtcdRecipeException) shouldBe true
            failure!!.isRpcEnded() shouldBe true
          }
          withClue("it isn't a failure to report") { stuckCall.recipe.exceptions.shouldBeEmpty() }
          client.isUnreachable.store(false)
          withClue("it left a key behind") {
            pollUntil(10.seconds) { etcd.leasedUnder(path).isEmpty() } shouldBe true
          }
          etcd.deleteChildren(path)
        }
      }
    }

    // All at the same time, since each takes as long as an RPC may
    "close() doesn't end a write whose outcome matters" {
      connectToEtcd(urls) { etcd ->
        etcd.deleteChildren("$base/sent")
        val checks =
          sentWrites.entries.mapIndexed { index, (name, prepare) ->
            inBackground {
              val client = HookedClient(etcd)
              val stuckCall = prepare(client, "$base/sent/$index")
              val stuck = client.unreachableFrom(stuckCall.from)
              val outcome = inBackground(stuckCall.call)
              stuck.awaitOrFail(10.seconds, name)
              Thread.sleep(200) // let the write be sent
              stuckCall.recipe.close()
              withClue("close() ended $name") {
                outcome.get(10, TimeUnit.SECONDS).exceptionOrNull().shouldNotBeNull().isRpcEnded() shouldBe false
              }
            }
          }
        checks.forEach { it.get(30, TimeUnit.SECONDS).getOrThrow() }
        etcd.deleteChildren("$base/sent")
      }
    }

    "close() ends a receive() that is finding out whether its claim landed" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/unresolved-claim"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        val queue = DistributedWorkQueue(client, path, SHORT_CLAIMS)
        queue.enqueue("job")
        client.loseNextTxnResponse.store(true)
        client.beforeTxn.store { client.unreachableFrom(client.beforeGet) } // from the claim's re-read
        val outcome = inBackground { queue.receive() }
        withClue("the claim wasn't re-read") { pollUntil(10.seconds) { client.isUnreachable.load() } shouldBe true }
        Thread.sleep(200) // let it go unanswered
        withClue("close() waited for it") { finishesWithin(10) { queue.close() } shouldBe true }
        withClue("it outlived close()") { pollUntil(5.seconds) { outcome.isDone } shouldBe true }
        outcome.get().isFailure shouldBe true
        DistributedWorkQueue(etcd, path).use { other ->
          withClue("the closed queue kept its claim on the item") {
            pollUntil(10.seconds) { other.tryReceive()?.ack() == true } shouldBe true
          }
        }
        etcd.deleteChildren(path)
      }
    }

    // It ends the sweep's RPC and then interrupts its thread, which may notice either one first
    "close() doesn't report the reclaim sweep that it stops" {
      val stalls =
        mapOf<String, (HookedClient) -> Unit>(
          "ended-rpc" to { client -> client.isUnreachable.store(true) },
          "interrupt" to { Thread.sleep(10_000) },
        )
      connectToEtcd(urls) { etcd ->
        for ((name, stall) in stalls) {
          val path = "$base/stopped-sweep/$name"
          etcd.deleteChildren(path)
          val client = HookedClient(etcd)
          val config = WorkQueueConfig(visibilityTimeoutSecs = SHORT_TTL_SECS, sweepInterval = 100.milliseconds)
          val queue = DistributedWorkQueue(client, path, config)
          queue.enqueue("job")
          queue.receive(10.seconds).shouldNotBeNull().ack() shouldBe true // starts the sweeper
          val sweeping = CountDownLatch(1)
          client.beforeGet.store {
            sweeping.countDown()
            stall(client)
          }
          sweeping.awaitOrFail(10.seconds, "a sweep")
          Thread.sleep(200) // let it stall
          client.isUnreachable.store(false) // so that close() can revoke the consumer lease
          withClue("close() waited for it") { finishesWithin(10) { queue.close() } shouldBe true }
          withClue("the sweeper is still running") {
            pollUntil(5.seconds) {
              Thread.getAllStackTraces().keys.none { it.name == "workqueue-sweeper[$path]" }
            } shouldBe true
          }
          withClue("a sweep stopped by its $name was reported") { queue.exceptions.shouldBeEmpty() }
          etcd.deleteChildren(path)
        }
      }
    }

    "the reads that work on a closed recipe still do" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/closed-reads"
        etcd.deleteChildren(path)
        val queue = DistributedQueue(etcd, "$path/queue").apply { enqueue("job") }
        queue.close()
        queue.size shouldBe 1

        ServiceRegistry(etcd, "$path/services").use { registry ->
          registry.registerService(ServiceInstance("svc", "{}"))
          val provider = ServiceProvider(etcd, "$path/services/names", "svc")
          provider.close()
          provider.getAllInstances().size shouldBe 1
        }

        val cache = PathChildrenCache(etcd, "$path/cache").start(buildInitial = true)
        cache.close()
        etcd.putValue("$path/cache/child", "value")
        cache.rebuild()
        cache.currentDataAsMap.keys shouldBe setOf("child")
        etcd.deleteChildren(path)
      }
    }

    // One outage for all of them, since each takes a TTL to close
    "close() gives up everything a recipe holds at the same time when etcd is unreachable" {
      connectToEtcd(urls) { etcd ->
        val held =
          holders.entries.mapIndexed { index, (name, hold) ->
            val path = "$base/held-$index"
            etcd.deleteChildren(path)
            val client = HookedClient(etcd)
            Holder(name, path, client, hold(client, path))
          }
        Thread.sleep(500) // let the barrier's waiters settle
        held.forEach { it.client.isUnreachable.store(true) }
        val closing = held.map { holder -> holder to inBackground { holder.recipe.close() } }
        for ((holder, closed) in closing) {
          val revokes = holder.client.unansweredRevokes
          withClue({ "etcd was asked to revoke only ${revokes.load()} of $HOLDS leases of ${holder.name} at first" }) {
            pollUntil((TTL_SECS - 1).seconds) { revokes.load() >= HOLDS } shouldBe true
          }
          withClue("close() waited for each of ${holder.name} in turn") {
            pollUntil((2 * TTL_SECS).seconds) { closed.isDone } shouldBe true
          }
          closed.get().getOrThrow()
          withClue("one of ${holder.name} was still being renewed") {
            pollUntil(10.seconds) { etcd.leasedUnder(holder.path).isEmpty() } shouldBe true
          }
          etcd.deleteChildren(holder.path)
        }
      }
    }
  }

  private companion object {
    const val HOLDS = 4
    const val TTL_SECS = 4L

    // Short, since an aborted acquisition gives up its lease, which takes this long in an outage
    const val LOCK_TTL_SECS = 2L

    // For a call that close() doesn't end: it lasts as long as one unanswered attempt
    val SHORT_RPCS = ResilienceConfig(rpc = RpcResilience(RetryPolicy.never, operationTimeout = 2.seconds))
    const val SHORT_TTL_SECS = 2L
    val SHORT_CLAIMS = WorkQueueConfig(visibilityTimeoutSecs = SHORT_TTL_SECS)
  }
}
