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

package io.etcd.recipes.election

import io.etcd.jetcd.Client
import io.etcd.recipes.common.ConnectionState
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RetryPolicy
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.WatchResilience
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * A [LeaderLatch] stays in the election through an etcd outage: a term that can't start is
 * retried under the watch retry policy, and a latch that finally gives up reports LOST
 * instead of presenting itself as healthy.
 */
class LeaderLatchRestartTests : StringSpec() {
  private val base = "/election/${javaClass.simpleName}"

  // One RPC attempt, and quick retries of a failed term start
  private fun quick(maxRetries: Int) =
    ResilienceConfig(
      watch = WatchResilience(RetryPolicy.bounded(maxRetries, 50.milliseconds)),
      rpc = RpcResilience(RetryPolicy.never),
    )

  private fun revokeLeaderLease(
    client: Client,
    electionPath: String,
  ) {
    val leaderKey = ElectionPaths.leaderKey(electionPath)
    client.leaseClient.revoke(client.getResponse(leaderKey).kvs.single().lease).get()
  }

  init {
    "a latch started while etcd is unreachable joins the election once it is back" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/start-in-outage"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.refuseKv.store(true)
        LeaderLatch(client, path, resilience = quick(1_000)).start().use { latch ->
          pollUntil(10.seconds) { latch.hasExceptions } shouldBe true
          client.refuseKv.store(false)
          withClue("the latch never joined the election") { latch.await(15.seconds) shouldBe true }
          latch.isHealthy() shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }

    "a leader that loses its lease in an outage contests again afterwards" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/lost-in-outage"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        LeaderLatch(client, path, resilience = quick(1_000)).start().use { latch ->
          latch.await(20.seconds) shouldBe true
          client.refuseKv.store(true)
          revokeLeaderLease(etcd, path)
          pollUntil(20.seconds) { !latch.hasLeadership } shouldBe true
          withClue("the next term started without etcd") {
            pollUntil(10.seconds) { latch.connectionState == ConnectionState.SUSPENDED } shouldBe true
          }
          client.refuseKv.store(false)
          withClue("the latch dropped out of the election") { latch.await(20.seconds) shouldBe true }
        }
        etcd.deleteChildren(path)
      }
    }

    "a latch that gives up on starting a term reports LOST" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/gives-up"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.refuseKv.store(true)
        LeaderLatch(client, path, resilience = quick(2)).start().use { latch ->
          withClue("a latch that left the election still reported ${latch.connectionState}") {
            pollUntil(10.seconds) { latch.connectionState == ConnectionState.LOST } shouldBe true
          }
          latch.isHealthy() shouldBe false
        }
        etcd.deleteChildren(path)
      }
    }

    "close() ends a latch that is waiting to retry a term" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        client.refuseKv.store(true)
        val slow =
          ResilienceConfig(
            watch = WatchResilience(RetryPolicy.bounded(10, 60.seconds)),
            rpc = RpcResilience(RetryPolicy.never),
          )
        val latch = LeaderLatch(client, "$base/close-while-retrying", resilience = slow).start()
        pollUntil(10.seconds) { latch.hasExceptions } shouldBe true
        withClue("close() waited out the retry delay") { measureTime { latch.close() } shouldBeLessThan 10.seconds }
      }
    }
  }
}
