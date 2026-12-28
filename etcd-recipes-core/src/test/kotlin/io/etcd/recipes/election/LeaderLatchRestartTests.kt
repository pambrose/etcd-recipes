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
import io.etcd.recipes.common.finishesWithin
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.grpc.Status
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * A [LeaderLatch] stays in the election through an etcd outage: a term that can't start is
 * retried under the watch retry policy, and a latch that finally gives up reports LOST
 * instead of presenting itself as healthy. It gives up at once when etcd refuses it (no
 * permission, say) or its client is closed, and `close()` never waits for a start in progress.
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

    "close() ends a latch whose start of a term is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        client.refuseKv.store(true)
        // The default RPC budget (five attempts of 30 s), as an application would have it
        val config = ResilienceConfig(watch = WatchResilience(RetryPolicy.bounded(1_000, 50.milliseconds)))
        val latch = LeaderLatch(client, "$base/close-while-starting", resilience = config)
        thread(isDaemon = true) { latch.start() }
        pollUntil(15.seconds) { latch.hasExceptions } shouldBe true
        client.hangKv.store(true) // from refusing calls to not answering them
        val asked = client.getOptions.size
        pollUntil(15.seconds) { client.getOptions.size > asked } shouldBe true
        withClue("close() waited for the stuck start") { finishesWithin(15) { latch.close() } shouldBe true }
      }
    }

    "close() releases a first start() that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        client.hangKv.store(true)
        val latch = LeaderLatch(client, "$base/close-first-start")
        val returned = CountDownLatch(1)
        thread(isDaemon = true) {
          latch.start()
          returned.countDown()
        }
        pollUntil(10.seconds) { client.getOptions.isNotEmpty() } shouldBe true
        withClue("close() waited for the stuck start") { finishesWithin(15) { latch.close() } shouldBe true }
        withClue("start() outlived close()") { returned.await(5, TimeUnit.SECONDS) shouldBe true }
      }
    }

    "a latch that etcd refuses reports LOST rather than retry forever" {
      connectToEtcd(urls) { etcd ->
        listOf(Status.PERMISSION_DENIED, Status.UNAUTHENTICATED).forEach { status ->
          val client = HookedClient(etcd)
          client.kvFaultStatus.store(status)
          client.refuseKv.store(true)
          LeaderLatch(client, "$base/refused-${status.code}").start().use { latch ->
            withClue("${status.code}: a latch that can never lead reports ${latch.connectionState}") {
              pollUntil(10.seconds) { latch.connectionState == ConnectionState.LOST } shouldBe true
            }
            latch.isHealthy() shouldBe false
          }
        }
      }
    }

    "a latch whose role can't write reports LOST, and leads once it can" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/read-only"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.kvFaultStatus.store(Status.PERMISSION_DENIED)
        client.refuseTxns.store(true)
        LeaderLatch(client, path, resilience = quick(1_000)).start().use { latch ->
          withClue("a latch that can't lead reports ${latch.connectionState}") {
            pollUntil(10.seconds) { latch.connectionState == ConnectionState.LOST } shouldBe true
          }
          latch.isHealthy() shouldBe false
          client.refuseTxns.store(false)
          withClue("the latch never recovered") { latch.await(20.seconds) shouldBe true }
          withClue("a leading latch reports ${latch.connectionState}") {
            pollUntil(5.seconds) { latch.isHealthy() } shouldBe true
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "a latch goes on retrying a failure that may pass" {
      connectToEtcd(urls) { etcd ->
        // A proxy's reset, or etcd's "too many requests": neither says anything about the next try
        listOf(Status.CANCELLED, Status.UNKNOWN, Status.RESOURCE_EXHAUSTED).forEach { status ->
          val path = "$base/passing-${status.code}"
          etcd.deleteChildren(path)
          val client = HookedClient(etcd)
          client.kvFaultStatus.store(status)
          client.refuseKv.store(true)
          LeaderLatch(client, path, resilience = quick(1_000)).start().use { latch ->
            pollUntil(10.seconds) { latch.hasExceptions } shouldBe true
            client.refuseKv.store(false)
            withClue("${status.code}: the latch left the election") { latch.await(15.seconds) shouldBe true }
          }
          etcd.deleteChildren(path)
        }
      }
    }

    "a latch on a closed client reports LOST" {
      val closed = connectToEtcd(urls)
      closed.close()
      LeaderLatch(closed, "$base/closed-client").start().use { latch ->
        withClue("the latch went on retrying a closed client; it reports ${latch.connectionState}") {
          pollUntil(10.seconds) { latch.connectionState == ConnectionState.LOST } shouldBe true
        }
      }
    }
  }
}
