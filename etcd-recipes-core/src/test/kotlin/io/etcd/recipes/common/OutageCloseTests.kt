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

import io.etcd.recipes.barrier.DistributedBarrierWithCount
import io.etcd.recipes.cache.NodeCache
import io.etcd.recipes.discovery.ServiceCache
import io.etcd.recipes.discovery.ServiceDiscovery
import io.etcd.recipes.discovery.ServiceInstance
import io.etcd.recipes.discovery.ServiceProvider
import io.etcd.recipes.discovery.ServiceRegistry
import io.etcd.recipes.election.LeaderObserver
import io.etcd.recipes.keyvalue.TransientKeyValue
import io.etcd.recipes.lock.DistributedReadWriteLock
import io.etcd.recipes.lock.DistributedSemaphore
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * `close()` while etcd is unreachable:
 *
 * - it ends a call that is stuck in an RPC, instead of waiting for the monitor that call holds
 *   until its retries run out (about two and a half minutes with the default budget);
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
          val locked = List(HOLDS) { inBackground { rwLock.readLock.lock() } }
          locked.forEach { it.get(10, TimeUnit.SECONDS).getOrThrow() }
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
          stuck.await(10, TimeUnit.SECONDS) shouldBe true
          Thread.sleep(200) // let the call go unanswered
          withClue("close() waited for it") { finishesWithin(10) { stuckCall.recipe.close() } shouldBe true }
          withClue("it outlived close()") { pollUntil(5.seconds) { outcome.isDone } shouldBe true }
          val failure = outcome.get().exceptionOrNull()
          withClue("it ended with ${outcome.get()}") {
            (failure is EtcdRecipeRuntimeException || failure is EtcdRecipeException) shouldBe true
            failure!!.isRpcEnded() shouldBe true
          }
          withClue("it isn't a failure to report") { stuckCall.recipe.exceptions shouldBe emptyList() }
          client.isUnreachable.store(false)
          withClue("it left a key behind") {
            pollUntil(10.seconds) { etcd.getChildrenKeys(path).isEmpty() } shouldBe true
          }
        }
      }
    }

    holders.entries.forEachIndexed { index, (name, hold) ->
      "close() gives up $name at the same time when etcd is unreachable" {
        connectToEtcd(urls) { etcd ->
          val path = "$base/held-$index"
          etcd.deleteChildren(path)
          val client = HookedClient(etcd)
          val recipe = hold(client, path)
          Thread.sleep(500) // let waiters settle
          client.isUnreachable.store(true)
          val closed = inBackground { recipe.close() }
          withClue({ "etcd was asked to revoke only ${client.unansweredRevokes.load()} of $HOLDS leases at first" }) {
            pollUntil((TTL_SECS - 1).seconds) { client.unansweredRevokes.load() >= HOLDS } shouldBe true
          }
          withClue("close() waited for each in turn") {
            pollUntil((2 * TTL_SECS).seconds) { closed.isDone } shouldBe true
          }
          closed.get().getOrThrow()
          withClue("something was still being renewed") {
            pollUntil(10.seconds) { etcd.getChildrenKeys(path).none { it.isHeldKey() } } shouldBe true
          }
          etcd.deleteChildren(path)
        }
      }
    }
  }

  // Not a key that outlives its holders: a semaphore's permit count, or a barrier's round
  private fun String.isHeldKey(): Boolean = !endsWith("/permits") && !endsWith("/ready")

  private companion object {
    const val HOLDS = 4
    const val TTL_SECS = 4L
  }
}
