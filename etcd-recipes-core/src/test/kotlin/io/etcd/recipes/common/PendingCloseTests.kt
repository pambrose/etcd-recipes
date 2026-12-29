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
import io.etcd.recipes.discovery.ServiceInstance
import io.etcd.recipes.discovery.ServiceRegistry
import io.etcd.recipes.lock.DistributedMutex
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

/**
 * Giving up a key bound to a lease takes one RPC, the lease's revoke. Deleting the key, or
 * releasing the lock, is a second way to do it, for when the revoke fails.
 */
class PendingCloseTests : StringSpec() {
  private val base = "/common/${javaClass.simpleName}"

  // Each takes something, and gives it up again
  private val releases =
    mapOf<String, (HookedClient, String, ResilienceConfig) -> Unit>(
      "unlocking a mutex" to { client, path, resilience ->
        DistributedMutex(client, path, TTL_SECS, resilience).use { mutex ->
          mutex.lock()
          mutex.unlock() shouldBe true
        }
      },
      "unregistering a service" to { client, path, resilience ->
        ServiceRegistry(client, path, TTL_SECS, resilience).use { registry ->
          val service = ServiceInstance("svc", "{}")
          registry.registerService(service)
          registry.unregisterService(service)
        }
      },
      "leaving a counted barrier" to { client, path, resilience ->
        DistributedBarrierWithCount(client, path, 1, TTL_SECS, resilience = resilience).use { barrier ->
          barrier.waitOnBarrier()
        }
      },
    )

  init {
    releases.entries.forEachIndexed { index, (name, release) ->
      "$name takes one RPC, and a second only when the first fails" {
        connectToEtcd(urls) { etcd ->
          for (failures in 0..1) {
            val path = "$base/$index-$failures"
            etcd.deleteChildren(path)
            val ops = CopyOnWriteArrayList<String>()
            val metrics =
              object : EtcdMetrics {
                override fun recordRpc(
                  opName: String,
                  duration: Duration,
                  attempts: Int,
                  failed: Boolean,
                ) {
                  ops += opName.substringBefore('(')
                }
              }
            val client = HookedClient(etcd)
            client.failLeaseRevokes.store(failures)
            release(client, path, ResilienceConfig(rpc = RpcResilience(RetryPolicy.never, metrics = metrics)))
            withClue("with $failures failed revokes, it made these RPCs: $ops") {
              ops.count { it == "deleteKey" || it == "unlock" } shouldBe failures
            }
            withClue("with $failures failed revokes, it left its key to the $TTL_SECS s TTL") {
              etcd.leasedUnder(path).shouldBeEmpty()
            }
            etcd.deleteChildren(path)
          }
        }
      }
    }
  }

  private companion object {
    const val TTL_SECS = 30L
  }
}
