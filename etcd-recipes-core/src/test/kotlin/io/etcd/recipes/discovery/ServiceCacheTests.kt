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

import io.etcd.jetcd.watch.WatchEvent.EventType
import io.etcd.recipes.common.ExceptionHolder
import io.etcd.recipes.common.awaitOrFail
import io.etcd.recipes.common.captureException
import io.etcd.recipes.common.checkForException
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.nonblockingThreads
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.etcd.recipes.common.whileRepeating
import io.github.oshai.kotlinlogging.KotlinLogging
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.seconds

class ServiceCacheTests : StringSpec() {
  init {
    "instances can be read while the only one comes and goes" {
      connectToEtcd(urls) { client ->
        val service = ServiceInstance("LoneService", TestPayload(0).toJson())
        withServiceDiscovery(client, "/discovery/ServiceCacheTests-lone") {
          withServiceCache(service.name) {
            start()
            whileRepeating({ instances }) {
              repeat(200) {
                registerService(service)
                unregisterService(service)
              }
            }
          }
        }
      }
    }

    "serviceCacheTest" {
      val path = "/discovery/ServiceCacheTests"
      val threadCount = 10
      val serviceCount = 10
      val name = "ServiceCacheTest"
      val holder = ExceptionHolder()
      val registerCounter = AtomicInt(0)
      val updateCounter = AtomicInt(0)
      val unregisterCounter = AtomicInt(0)
      val totalCounter = AtomicInt(0)

      val expectedTotal = (threadCount * serviceCount) * 3

      connectToEtcd(urls) { client ->
        withServiceDiscovery(client, path) {
          withServiceCache(name) {
            start()

            instances.size shouldBe 0
            serviceName shouldBe name
            urls shouldBe urls

            addListenerForChanges { eventType, isAdd, instanceKey, serviceInstance ->
              captureException(holder) {
                instanceKey.split("/").first() shouldBe name

                if (eventType == EventType.PUT) {
                  if (isAdd) registerCounter.incrementAndFetch() else updateCounter.incrementAndFetch()

                  serviceInstance?.name shouldBe name
                }

                if (eventType == EventType.DELETE) {
                  unregisterCounter.incrementAndFetch()
                  serviceInstance?.name shouldBe name
                }
              }
            }

            addListenerForChanges { _, _, _, _ -> totalCounter.incrementAndFetch() }

            val (finishedLatch, holder2) =
              nonblockingThreads(threadCount) {
                withServiceDiscovery(client, path) {
                  repeat(serviceCount) {
                    val service = ServiceInstance(name, TestPayload(it).toJson())
                    logger.debug { "Registering: ${service.name} ${service.id}" }
                    registerService(service)

                    val payload = TestPayload.toObject(service.jsonPayload)
                    payload.testval *= -1
                    service.jsonPayload = payload.toJson()
                    logger.debug { "Updating: ${service.name} ${service.id}" }
                    updateService(service)

                    logger.debug { "Unregistering: ${service.name} ${service.id}" }
                    unregisterService(service)
                  }
                }
              }
            finishedLatch.awaitOrFail()
            holder2.checkForException()

            // Wait for the watch stream to drain *before* the cache closes:
            // closing the cache cancels the watcher and drops any in-flight
            // events. On slow runners the producer threads finish ahead of
            // the watch delivery, so polling outside this block races the
            // close path and can lose tail events.
            pollUntil(30.seconds) { totalCounter.load() == expectedTotal } shouldBe true
          }
        }
      }

      holder.checkForException()
      registerCounter.load() shouldBe threadCount * serviceCount
      updateCounter.load() shouldBe threadCount * serviceCount
      unregisterCounter.load() shouldBe threadCount * serviceCount
      totalCounter.load() shouldBe expectedTotal
    }
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
