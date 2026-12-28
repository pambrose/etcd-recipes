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

package io.etcd.recipes.barrier

import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.deleteKey
import io.etcd.recipes.common.finishesWithin
import io.etcd.recipes.common.getChildCount
import io.etcd.recipes.common.inBackground
import io.etcd.recipes.common.isKeyPresent
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.putValue
import io.etcd.recipes.common.urls
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * A barrier must report an infrastructure failure as one. The barriers caught every
 * `EtcdRecipeRuntimeException` from lease setup and reported it as a lost CAS:
 * `setBarrier()` returned `false` ("another client holds the barrier") and
 * `waitOnBarrier` threw "Failed to set waitingPath" (documented as a key collision) when
 * etcd had in fact refused or failed the lease grant. A timed wait is over at its timeout,
 * though, and `close()` doesn't wait for the RPC in progress, whether or not etcd answers.
 */
class BarrierInfrastructureFailureTests : StringSpec() {
  private val base = "/barriers/${javaClass.simpleName}"

  private fun permissionDenied() =
    StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("etcdserver: permission denied"))

  private fun Throwable.hasStatus(code: Status.Code) =
    generateSequence(this) { it.cause.takeIf { c -> c !== it } }.any {
      it is StatusRuntimeException &&
      it.status.code == code
    }

  init {
    "setBarrier reports a failed lease grant instead of claiming the barrier is held" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/set"
        etcd.deleteKey(path)
        val client = HookedClient(etcd)

        DistributedBarrier(client, path).use { barrier ->
          client.beforeLeaseGrant.store { throw permissionDenied() }
          val e = shouldThrow<EtcdRecipeRuntimeException> { barrier.setBarrier() }
          e.hasStatus(Status.Code.PERMISSION_DENIED) shouldBe true
        }
        etcd.isKeyPresent(path) shouldBe false
      }
    }

    "a timed waitOnBarrier returns close to its timeout when etcd is unreachable" {
      connectToEtcd(urls) { etcd ->
        listOf(false, true).forEach { waitOnMissing ->
          val path = "$base/unreachable-$waitOnMissing"
          etcd.putValue(path, "set")
          val client = HookedClient(etcd)
          DistributedBarrier(client, path, waitOnMissingBarriers = waitOnMissing).use { barrier ->
            // At the first read, then at the last one before the wait parks
            listOf("start", "watching").forEach { stage ->
              if (stage == "start") client.hangKv.store(true) else client.afterWatch.store { client.hangKv.store(true) }
              var waited: Result<Boolean>? = null
              withClue("$stage: waitOnBarrier(500 ms) outlived its timeout") {
                finishesWithin(8) { waited = runCatching { barrier.waitOnBarrier(500.milliseconds) } } shouldBe true
              }
              withClue("$stage: waitOnBarrier threw ${waited!!.exceptionOrNull()}") {
                waited.getOrNull() shouldBe false
              }
              client.hangKv.store(false)
            }
          }
          etcd.deleteKey(path)
        }
      }
    }

    "a very short timeout still sees that the barrier is lifted" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/short-timeout"
        etcd.deleteKey(path)
        DistributedBarrier(etcd, path, waitOnMissingBarriers = false).use { barrier ->
          barrier.waitOnBarrier(1.milliseconds) shouldBe true
        }
      }
    }

    "a timed wait on a counted barrier returns close to its timeout when etcd is unreachable" {
      connectToEtcd(urls) { etcd ->
        val stages =
          mapOf<String, (HookedClient) -> Unit>(
            "joining" to { it.unreachableFrom(it.beforeTxn) },
            "granting the lease" to { it.unreachableFrom(it.beforeLeaseGrant) },
            "registering" to { it.beforeLeaseGrant.store { it.unreachableFrom(it.beforeTxn) } },
            "checking" to { it.unreachableFrom(it.beforeGet) },
            "watching" to { it.unreachableFrom(it.afterWatch) },
          )
        stages.forEach { (stage, cutOff) ->
          val path = "$base/counted-unreachable-${stage.filter { it.isLetter() }}"
          etcd.deleteChildren(path)
          val client = HookedClient(etcd)
          DistributedBarrierWithCount(client, path, memberCount = 2).use { barrier ->
            cutOff(client)
            var waited: Result<Boolean>? = null
            withClue("$stage: waitOnBarrier(500 ms) outlived its timeout") {
              finishesWithin(5) { waited = runCatching { barrier.waitOnBarrier(500.milliseconds) } } shouldBe true
            }
            withClue("$stage: etcd was never cut off") { client.isUnreachable.load() shouldBe true }
            withClue("$stage: waitOnBarrier threw ${waited!!.exceptionOrNull()}") { waited.getOrNull() shouldBe false }
            client.isUnreachable.store(false)
          }
          etcd.deleteChildren(path)
        }
      }
    }

    "a counted barrier's timeout counts the time its setup takes" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/counted-slow-setup"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        DistributedBarrierWithCount(client, path, memberCount = 2).use { barrier ->
          client.beforeLeaseGrant.store { Thread.sleep(1_500) }
          val elapsed = measureTime { barrier.waitOnBarrier(2.seconds) shouldBe false }
          withClue("a 2 s wait took $elapsed") { elapsed shouldBeLessThan 3.seconds }
        }
        etcd.deleteChildren(path)
      }
    }

    "the last member trips a counted barrier however short its timeout" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/counted-short-timeout"
        etcd.deleteChildren(path)
        DistributedBarrierWithCount(etcd, path, memberCount = 1).use { barrier ->
          barrier.waitOnBarrier(1.milliseconds) shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }

    "a counted barrier's wait survives a brief failure while it joins or registers" {
      connectToEtcd(urls) { etcd ->
        // The transaction fails, or commits but its response is lost
        val faults =
          mapOf<String, (HookedClient) -> Unit>(
            "refused" to { it.refuseKvCalls.store(1) },
            "response lost" to { it.loseNextTxnResponse.store(true) },
          )
        faults.forEach { (fault, inject) ->
          listOf("join", "register").forEach { stage ->
            val path = "$base/counted-brief-${fault.first()}-$stage"
            etcd.deleteChildren(path)
            val client = HookedClient(etcd)
            DistributedBarrierWithCount(client, path, memberCount = 1).use { barrier ->
              if (stage == "join") inject(client) else client.beforeLeaseGrant.store { inject(client) }
              val waited = runCatching { barrier.waitOnBarrier(20.seconds) }
              withClue("$stage, $fault: the wait failed with ${waited.exceptionOrNull()}") {
                waited.getOrNull() shouldBe true
              }
            }
            withClue("$stage, $fault: keys were left behind") { etcd.getChildCount(path) shouldBe 0L }
          }
        }
      }
    }

    "close() doesn't wait for a setBarrier() or removeBarrier() that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val stages =
          mapOf<String, (HookedClient) -> CountDownLatch>(
            "reading" to { it.unreachableFrom(it.beforeGet) },
            "granting the lease" to { it.unreachableFrom(it.beforeLeaseGrant) },
            "setting" to { it.unreachableFrom(it.beforeTxn) },
            "removing" to { it.unreachableFrom(it.beforeDelete) },
          )
        stages.forEach { (stage, cutOff) ->
          val path = "$base/close-while-${stage.filter { it.isLetter() }}"
          etcd.deleteKey(path)
          val client = HookedClient(etcd)
          val barrier = DistributedBarrier(client, path)
          if (stage == "removing") barrier.setBarrier() shouldBe true
          val stuck = cutOff(client)
          val outcome = inBackground { if (stage == "removing") barrier.removeBarrier() else barrier.setBarrier() }
          stuck.await(10, TimeUnit.SECONDS) shouldBe true
          Thread.sleep(200) // let the call go unanswered
          withClue("$stage: close() waited for the stuck call") {
            finishesWithin(10) { barrier.close() } shouldBe true
          }
          withClue("$stage: the stuck call outlived close()") {
            pollUntil(5.seconds) { outcome.isDone } shouldBe true
          }
          withClue("$stage: the stuck call reported ${outcome.get()}") {
            outcome.get().exceptionOrNull().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
          }
          client.isUnreachable.store(false)
          withClue("$stage: the barrier outlived close()") {
            pollUntil(10.seconds) { !etcd.isKeyPresent(path) } shouldBe true
          }
        }
      }
    }

    "close() releases a waiter that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val stages =
          mapOf<String, (HookedClient) -> CountDownLatch>(
            "starting" to { it.unreachableFrom(it.beforeGet) },
            "watching" to { it.unreachableFrom(it.afterWatch) },
          )
        stages.forEach { (stage, cutOff) ->
          val path = "$base/close-waiter-$stage"
          etcd.putValue(path, "set")
          val client = HookedClient(etcd)
          val barrier = DistributedBarrier(client, path, waitOnMissingBarriers = false)
          val stuck = cutOff(client)
          val waited = inBackground { barrier.waitOnBarrier() }
          stuck.await(10, TimeUnit.SECONDS) shouldBe true
          Thread.sleep(200) // let the call go unanswered
          withClue("$stage: close() waited for the stuck waiter") {
            finishesWithin(10) { barrier.close() } shouldBe true
          }
          withClue("$stage: the waiter outlived close()") { pollUntil(5.seconds) { waited.isDone } shouldBe true }
          withClue("$stage: the waiter ended with ${waited.get()}") { waited.get().getOrNull() shouldBe false }
          etcd.deleteKey(path)
        }
      }
    }

    "a barrier set as close() begins is lifted by the time close() returns" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/set-during-close"
        etcd.deleteKey(path)
        val client = HookedClient(etcd)
        val barrier = DistributedBarrier(client, path)
        val closed = CountDownLatch(1)
        client.beforeTxn.store {
          thread(isDaemon = true) {
            barrier.close()
            closed.countDown()
          }
          Thread.sleep(300) // let close() begin
        }
        runCatching { barrier.setBarrier() }
        closed.await(10, TimeUnit.SECONDS) shouldBe true
        withClue("the barrier outlived close()") { etcd.isKeyPresent(path) shouldBe false }
      }
    }

    "waitOnBarrier reports a failed lease grant instead of a waiting-key collision" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/wait"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)

        DistributedBarrierWithCount(client, path, memberCount = 2).use { barrier ->
          client.beforeLeaseGrant.store { throw permissionDenied() }
          val e = shouldThrow<EtcdRecipeRuntimeException> { barrier.waitOnBarrier(10, TimeUnit.SECONDS) }
          e.hasStatus(Status.Code.PERMISSION_DENIED) shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }
  }
}
