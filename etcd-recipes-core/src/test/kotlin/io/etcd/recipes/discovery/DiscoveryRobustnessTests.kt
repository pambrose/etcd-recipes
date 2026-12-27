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

package io.etcd.recipes.discovery

import io.etcd.jetcd.Client
import io.etcd.jetcd.KV
import io.etcd.jetcd.KeyValue
import io.etcd.jetcd.kv.GetResponse
import io.etcd.jetcd.options.LeaseOption
import io.etcd.jetcd.watch.WatchEvent.EventType
import io.etcd.recipes.cache.PathChildrenCache
import io.etcd.recipes.cache.PathChildrenCacheEvent
import io.etcd.recipes.common.ConnectionState
import io.etcd.recipes.common.EtcdRecipeException
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.LeaseResilience
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RetryPolicy
import io.etcd.recipes.common.appendToPath
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.putValue
import io.etcd.recipes.common.urls
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Discovery must survive what other writers leave in etcd, and must not accumulate state:
 *
 * - a malformed or newer-schema instance entry is skipped (and reported), never an outage
 *   for the whole service — in the cache, the one-shot queries, and a provider's direct reads;
 * - `ServiceProvider` counts errors within a `downPeriod` window and forgets instances that
 *   are gone or whose window has lapsed;
 * - the façade doesn't keep closed caches and providers, `queryForNames()` returns service
 *   names, an unstarted cache closes quietly, and a cache's own start worker doesn't keep
 *   the JVM alive;
 * - the façade reports a registration it lost until it is registered again or removed, a
 *   disabled instance gets no traffic, and a malformed instance fails a lookup with the
 *   exception the lookup declares.
 */
class DiscoveryRobustnessTests : StringSpec() {
  private val base = "/discovery/${javaClass.simpleName}"

  // A newer library version's instance: the same JSON plus a field this version doesn't know.
  private fun newerSchemaJson(instance: ServiceInstance) = instance.toJson().replaceFirst("{", "{\"weight\":5,")

  // A mocked client whose ranged GET serves whatever [current] returns at call time.
  private fun clientServing(
    all: List<Pair<String, String>>,
    current: () -> List<Pair<String, String>>,
  ): Client {
    val kvs =
      all.associateWith { (id, json) ->
        mockk<KeyValue> {
          every { key } returns "/services/names/svc/$id".asByteSequence
          every { value } returns json.asByteSequence
        }
      }
    val resp =
      mockk<GetResponse> {
        every { this@mockk.kvs } answers { current().map { kvs.getValue(it) } }
        every { isMore } returns false
      }
    val kv = mockk<KV> { every { get(any(), any()) } returns CompletableFuture.completedFuture(resp) }
    return mockk { every { kvClient } returns kv }
  }

  private fun clientServing(entries: List<Pair<String, String>>) = clientServing(entries) { entries }

  init {
    "a malformed or newer-schema instance doesn't break the cache's reads" {
      connectToEtcd(urls) { client ->
        val path = "$base/cache-priming"
        client.deleteChildren(path)
        val namesPath = path.appendToPath("/names")
        val good = serviceInstance("svc", "good")
        val newer = serviceInstance("svc", "newer")
        client.putValue(namesPath.appendToPath("svc/${good.id}"), good.toJson())
        client.putValue(namesPath.appendToPath("svc/${newer.id}"), newerSchemaJson(newer))
        client.putValue(namesPath.appendToPath("svc/bad"), "not json")

        ServiceCache(client, namesPath, "svc").start().use { cache ->
          withClue("one bad entry broke reads of every instance") {
            cache.instances.map { it.jsonPayload } shouldContainExactlyInAnyOrder ["good", "newer"]
          }
          withClue("the skipped entry wasn't reported") {
            pollUntil(5.seconds) { cache.exceptions.isNotEmpty() } shouldBe true
            cache.exceptions.single().message shouldContain "svc/bad"
          }
        }
        client.deleteChildren(path)
      }
    }

    "a malformed entry arriving through the watch is skipped, and replaces a stale instance" {
      connectToEtcd(urls) { client ->
        val path = "$base/cache-watch"
        client.deleteChildren(path)
        val namesPath = path.appendToPath("/names")
        val good = serviceInstance("svc", "good")
        val spoiled = serviceInstance("svc", "spoiled")
        client.putValue(namesPath.appendToPath("svc/${good.id}"), good.toJson())
        client.putValue(namesPath.appendToPath("svc/${spoiled.id}"), spoiled.toJson())

        ServiceCache(client, namesPath, "svc").start().use { cache ->
          val events = CopyOnWriteArrayList<Pair<EventType, String>>()
          cache.addListenerForChanges { type, _, key, _ -> events += type to key }
          client.putValue(namesPath.appendToPath("svc/bad"), "not json")
          client.putValue(namesPath.appendToPath("svc/${spoiled.id}"), "{\"truncated\":")
          pollUntil(10.seconds) { cache.exceptions.size >= 2 } shouldBe true
          withClue("a bad entry from the watch broke reads of every instance") {
            cache.instances.map { it.jsonPayload } shouldBe ["good"]
          }
          withClue("listeners weren't told the overwritten instance is gone") {
            events shouldBe [EventType.DELETE to "svc/${spoiled.id}"]
          }
        }
        client.deleteChildren(path)
      }
    }

    "queryForInstances skips a malformed entry" {
      connectToEtcd(urls) { client ->
        val path = "$base/query"
        client.deleteChildren(path)
        ServiceDiscovery(client, path).use { sd ->
          val good = serviceInstance("svc", "good")
          sd.registerService(good)
          client.putValue(path.appendToPath("/names/svc/bad"), "not json")
          withClue("one bad entry broke queryForInstances") { sd.queryForInstances("svc") shouldBe [good] }
          pollUntil(5.seconds) { sd.exceptions.isNotEmpty() } shouldBe true
        }
        client.deleteChildren(path)
      }
    }

    "a provider's direct reads skip a malformed entry" {
      val good = serviceInstance("svc", "good")
      val entries = ["good" to good.toJson(), "bad" to "not json"]
      val provider = ServiceProvider(clientServing(entries), "/services/names", "svc")
      withClue("one bad entry broke getInstance") { provider.getInstance() shouldBe good }
      pollUntil(5.seconds) { provider.exceptions.isNotEmpty() } shouldBe true
    }

    "an instance JSON with fields this version doesn't know still decodes" {
      val instance = serviceInstance("svc", "payload")
      ServiceInstance.toObject(newerSchemaJson(instance)) shouldBe instance
    }

    "errors further apart than the down period don't eject an instance" {
      val alive = serviceInstance("svc", "alive")
      val flaky = serviceInstance("svc", "flaky")
      val provider =
        ServiceProvider(
          clientServing(["alive" to alive.toJson(), "flaky" to flaky.toJson()]),
          "/services/names",
          "svc",
          strategy = RoundRobinStrategy(),
          errorThreshold = 2,
          downPeriod = 300.milliseconds,
        )
      provider.noteError(flaky)
      Thread.sleep(500)
      provider.noteError(flaky) // the first error's window has lapsed: this is the first again
      withClue("two errors 500 ms apart ejected the instance for a 300 ms window") {
        (1..4).map { provider.getInstance() } shouldBe [alive, flaky, alive, flaky]
      }
    }

    "down entries for vanished instances and lapsed windows are pruned" {
      val alive = serviceInstance("svc", "alive")
      val flaky = serviceInstance("svc", "flaky")
      val gone = serviceInstance("svc", "gone")
      val provider =
        ServiceProvider(
          clientServing(["alive" to alive.toJson(), "flaky" to flaky.toJson()]),
          "/services/names",
          "svc",
          errorThreshold = 3,
          downPeriod = 300.milliseconds,
        )
      provider.noteError(gone)
      provider.getInstance()
      withClue("an instance that's no longer registered kept its down entry") { provider.downEntryCount shouldBe 0 }

      provider.noteError(flaky)
      provider.getInstance()
      withClue("an entry inside its window was dropped") { provider.downEntryCount shouldBe 1 }
      Thread.sleep(500)
      provider.getInstance()
      withClue("an entry whose window lapsed was kept") { provider.downEntryCount shouldBe 0 }
    }

    "queryForNames returns each service name once" {
      connectToEtcd(urls) { client ->
        val path = "$base/names"
        client.deleteChildren(path)
        ServiceDiscovery(client, path).use { sd ->
          sd.registerService(serviceInstance("alpha", "1"))
          sd.registerService(serviceInstance("alpha", "2"))
          sd.registerService(serviceInstance("beta", "3"))
          sd.queryForNames() shouldBe ["alpha", "beta"]
        }
        client.deleteChildren(path)
      }
    }

    "the façade doesn't keep caches and providers after they close" {
      connectToEtcd(urls) { client ->
        val path = "$base/tracked"
        client.deleteChildren(path)
        ServiceDiscovery(client, path).use { sd ->
          repeat(10) {
            sd.withServiceCache("svc") { start() }
            sd.withServiceProvider("svc") { start() }
          }
          withClue("closed caches and providers are still tracked") { sd.trackedCount shouldBeLessThanOrEqual 2 }
        }
        client.deleteChildren(path)
      }
    }

    "an unstarted ServiceCache closes quietly" {
      connectToEtcd(urls) { client ->
        ServiceCache(client, "$base/unstarted/names", "svc").close()
      }
    }

    "a PathChildrenCache's own start worker is a daemon thread" {
      connectToEtcd(urls) { client ->
        val path = "$base/daemon"
        client.deleteChildren(path)
        val daemon = AtomicReference<Boolean?>(null)
        PathChildrenCache(client, path).use { cache ->
          cache.addListener { event ->
            if (event.type == PathChildrenCacheEvent.Type.INITIALIZED) daemon.store(Thread.currentThread().isDaemon)
          }
          cache.start(PathChildrenCache.StartMode.POST_INITIALIZED_EVENT)
          pollUntil(10.seconds) { daemon.load() != null } shouldBe true
          withClue("the start worker would keep the JVM alive") { daemon.load() shouldBe true }
        }
      }
    }

    "the façade reports a registration whose lease could not be healed" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/lost-registration"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.stallKeepAlives.store(true)
        val resilience = ResilienceConfig(lease = LeaseResilience.DISABLED)
        ServiceDiscovery(client, path, resilienceConfig = resilience).use { sd ->
          sd.registerService(serviceInstance("svc", "payload"))
          client.stalledKeepAlives.single().onCompleted() // the lease outlived its TTL unrenewed
          withClue("the façade still reported ${sd.connectionState}") {
            pollUntil(10.seconds) { sd.connectionState == ConnectionState.LOST } shouldBe true
          }
          sd.isHealthy() shouldBe false
          pollUntil(5.seconds) { sd.hasExceptions } shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }

    "the façade is healthy again once every lost registration was replaced or removed" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/recovered-registration"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.stallKeepAlives.store(true)
        val resilience = ResilienceConfig(lease = LeaseResilience.DISABLED)
        ServiceDiscovery(client, path, resilienceConfig = resilience).use { sd ->
          val replaced = serviceInstance("svc", "replaced")
          val removed = serviceInstance("svc", "removed")
          sd.registerService(replaced)
          sd.registerService(removed)
          client.stalledKeepAlives.forEach { it.onCompleted() } // both leases ran out unrenewed
          pollUntil(10.seconds) { sd.connectionState == ConnectionState.LOST } shouldBe true
          val states = CopyOnWriteArrayList<ConnectionState>()
          sd.addConnectionStateListener { state, _ -> states += state }

          client.stallKeepAlives.store(false)
          pollUntil(15.seconds) { sd.queryForInstances("svc").isEmpty() } shouldBe true
          sd.registerService(replaced)
          Thread.sleep(500)
          withClue("the other registration is still lost") { sd.isHealthy() shouldBe false }

          sd.unregisterService(removed)
          withClue("no registration is lost any more, yet the façade reports ${sd.connectionState}") {
            pollUntil(10.seconds) { sd.isHealthy() } shouldBe true
          }
          sd.queryForInstances("svc") shouldBe listOf(replaced)
          states shouldBe listOf(ConnectionState.RECONNECTED)
        }
        etcd.deleteChildren(path)
      }
    }

    "unregistering a service whose lease is still being healed ends the trouble it reported" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/unregistered-while-healing"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.stallKeepAlives.store(true)
        val resilience = ResilienceConfig(lease = LeaseResilience(RetryPolicy { _, _ -> 1.minutes }))
        ServiceDiscovery(client, path, resilienceConfig = resilience).use { sd ->
          val service = serviceInstance("svc", "healing")
          sd.registerService(service)
          client.stalledKeepAlives.single().onCompleted()
          pollUntil(10.seconds) { sd.connectionState == ConnectionState.LOST } shouldBe true
          sd.unregisterService(service)
          withClue("nothing is registered any more, yet the façade reports ${sd.connectionState}") {
            pollUntil(5.seconds) { sd.isHealthy() } shouldBe true
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "a registration whose lease etcd still holds for under a second is kept" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/last-second"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        val quickHeals = LeaseResilience(RetryPolicy.bounded(maxAttempts = 20, delay = 10.milliseconds))
        client.stallKeepAlives.store(true)
        ServiceDiscovery(client, path, resilienceConfig = ResilienceConfig(lease = quickHeals)).use { sd ->
          val service = serviceInstance("svc", "payload")
          sd.registerService(service)
          val key = path.appendToPath("names/svc/${service.id}")
          val lease = etcd.getResponse(key).kvs.single().lease
          // etcd rounds the remaining TTL down, so it says 0 while the lease and key are alive
          pollUntil(5.seconds, 10.milliseconds) {
            etcd.leaseClient.timeToLive(lease, LeaseOption.DEFAULT).get().ttl <= 0L
          } shouldBe true
          client.stallKeepAlives.store(false) // the link is back
          client.stalledKeepAlives.single().onCompleted()
          Thread.sleep(6_000) // well past the first lease's life
          withClue("the instance is gone from etcd for good") { etcd.getResponse(key).kvs.size shouldBe 1 }
          sd.isHealthy() shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }

    "a provider never selects a disabled instance" {
      val enabled = serviceInstance("svc", "enabled")
      val draining = serviceInstance("svc", "draining").apply { this.enabled = false }
      val both = clientServing(["enabled" to enabled.toJson(), "draining" to draining.toJson()])
      ServiceProvider(both, "/services/names", "svc", RoundRobinStrategy()).let { provider ->
        List(6) { provider.getInstance() }.toSet() shouldBe setOf(enabled)
        provider.getAllInstances() shouldContainExactlyInAnyOrder [enabled, draining]
      }
      val onlyDraining = clientServing(["draining" to draining.toJson()])
      shouldThrow<EtcdRecipeException> { ServiceProvider(onlyDraining, "/services/names", "svc").getInstance() }
    }

    "queryForInstance reports a malformed instance with the exception it declares" {
      connectToEtcd(urls) { client ->
        val path = "$base/malformed-lookup"
        client.deleteChildren(path)
        client.putValue(path.appendToPath("names/svc/bad"), "not json")
        ServiceDiscovery(client, path).use { sd ->
          val failure = shouldThrow<EtcdRecipeException> { sd.queryForInstance("svc", "bad") }
          failure.message.orEmpty() shouldContain "svc/bad"
          (failure.cause is IllegalArgumentException) shouldBe true
        }
        client.deleteChildren(path)
      }
    }
  }
}
