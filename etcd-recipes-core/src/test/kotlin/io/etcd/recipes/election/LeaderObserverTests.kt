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

import com.pambrose.common.concurrent.BooleanMonitor
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RetryPolicy
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.WatchRecoveryEvent
import io.etcd.recipes.common.awaitOrFail
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.inBackground
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Non-candidate election observation: current-leader snapshot, hand-off tracking, and
 * listener take/relinquish notifications. The blocking/Java counterpart to the
 * coroutine `leadershipAsFlow`.
 */
class LeaderObserverTests : StringSpec() {
  private val path = "/election/${javaClass.simpleName}"

  init {
    beforeSpec { urls }

    "currentLeader is null on a vacant election" {
      connectToEtcd(urls) { client ->
        client.deleteChildren(path)
        LeaderObserver(client, "$path/vacant").use { observer ->
          observer.start()
          observer.currentLeader shouldBe null
        }
      }
    }

    "observer seeds currentLeader from an already-elected leader on start" {
      connectToEtcd(urls) { client ->
        client.deleteChildren(path)
        val electionPath = "$path/seed"
        val release = BooleanMonitor(false)
        val led = BooleanMonitor(false)
        val latch = LeaderLatch(client, electionPath, clientId = "sitting-leader").start()
        try {
          latch.await(20.seconds) shouldBe true
          LeaderObserver(client, electionPath).use { observer ->
            observer.start()
            observer.currentLeader shouldBe "sitting-leader"
          }
        } finally {
          release.set(true)
          led.set(true)
          latch.close()
        }
      }
    }

    "a start that fails can be tried again" {
      connectToEtcd(urls) { etcd ->
        val electionPath = "$path/retry-start"
        val client = HookedClient(etcd)
        val resilience = ResilienceConfig(rpc = RpcResilience(RetryPolicy.never))
        LeaderObserver(client, electionPath, resilience).use { observer ->
          client.refuseKvCalls.store(1) // etcd is unreachable as the service boots
          shouldThrow<EtcdRecipeRuntimeException> { observer.start() }
          observer.start()
          LeaderLatch(etcd, electionPath, clientId = "late-leader").start().use {
            pollUntil(20.seconds) { observer.currentLeader == "late-leader" } shouldBe true
          }
          shouldThrow<EtcdRecipeRuntimeException> { observer.start() } // still one-shot once started
        }
      }
    }

    "close() ends the re-read after a recovery, which isn't reported as a failure" {
      connectToEtcd(urls) { etcd ->
        val electionPath = "$path/close-during-recovery"
        val client = HookedClient(etcd)
        val observer = LeaderObserver(client, electionPath)
        val errors = CopyOnWriteArrayList<Throwable>()
        observer.addListener(
          object : LeaderListener {
            override fun takeLeadership(leaderName: String) = Unit

            override fun relinquishLeadership() = Unit

            override fun onError(e: Throwable) {
              errors += e
            }
          },
        )
        observer.start()
        val stuck = client.unreachableFrom(client.beforeGet)
        val key = ElectionPaths.leaderKey(electionPath)
        val recovery = inBackground { observer.onRecovery(WatchRecoveryEvent.Resubscribed(key, resumeRevision = 0L)) }
        stuck.awaitOrFail(10.seconds, "the re-read")
        Thread.sleep(200) // let it go unanswered
        observer.closableRpcs.end() // what close() does first, before it drops the listeners
        withClue("the re-read outlived close()") { pollUntil(5.seconds) { recovery.isDone } shouldBe true }
        errors shouldBe emptyList()
        observer.exceptions shouldBe emptyList()
        observer.close()
      }
    }

    "currentLeader and listeners track a leadership hand-off" {
      connectToEtcd(urls) { client ->
        client.deleteChildren(path)
        val electionPath = "$path/handoff"
        val takes = CopyOnWriteArrayList<String>()
        val relinquishes = BooleanMonitor(false)

        LeaderObserver(client, electionPath).use { observer ->
          observer.addListener(
            object : LeaderListener {
              override fun takeLeadership(leaderName: String) {
                takes += leaderName
              }

              override fun relinquishLeadership() {
                relinquishes.set(true)
              }
            },
          )
          observer.start()

          val first = LeaderLatch(client, electionPath, clientId = "first").start()
          first.await(20.seconds) shouldBe true
          pollUntil(15.seconds) { observer.currentLeader == "first" } shouldBe true

          val second = LeaderLatch(client, electionPath, clientId = "second").start()
          first.close() // hand off first -> second
          pollUntil(20.seconds) { observer.currentLeader == "second" } shouldBe true
          second.close()

          takes.contains("first") shouldBe true
          takes.contains("second") shouldBe true
          relinquishes.get() shouldBe true
        }
      }
    }
  }
}
