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
import io.etcd.recipes.common.WatchResilience
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.deleteKey
import io.etcd.recipes.common.finishesWithin
import io.etcd.recipes.common.getValue
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.putValue
import io.etcd.recipes.common.urls
import io.etcd.recipes.coroutines.leadershipAsFlow
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A `LeaderSelector` candidacy runs every election attempt and its term on one thread,
 * which the leader-key watch only signals:
 *
 * - `close()` waits for a term won through the watch, as it does for one won at `start()`;
 * - a step-down can't let a second term start while the first is still unwinding;
 * - a step-down's interrupt never lands once `takeLeadership` has returned, and an interrupt
 *   from elsewhere during the term's cleanup can't leave `close()` hanging;
 * - an attempt that fails (not a lost CAS) is retried rather than leaving the election
 *   leaderless;
 * - `close()` ends the RPC in progress rather than wait for it when etcd is unreachable;
 * - a candidate that etcd refuses to let write reports LOST until a claim is accepted;
 * - `start()` can't hang: not on a single-thread executor, not on a closed client, and a
 *   rejected start leaves the selector closable;
 * - the leader-key watches (selector, observer, and flow) are anchored at the revision
 *   they read, so a hand-off during setup isn't missed.
 */
class LeaderSelectorCandidacyTests : StringSpec() {
  private val base = "/election/${javaClass.simpleName}"

  private fun blockingLeader(release: CountDownLatch) =
    object : LeaderSelectorListenerAdapter() {
      override fun takeLeadership(selector: LeaderSelector) {
        release.await()
      }
    }

  // Runs [body] while another candidate leads the election on [path]
  private fun whileLed(
    etcd: Client,
    path: String,
    body: () -> Unit,
  ) {
    val release = CountDownLatch(1)
    LeaderSelector(etcd, path, blockingLeader(release)).start().use { leader ->
      try {
        pollUntil(10.seconds) { leader.isLeader } shouldBe true
        body()
      } finally {
        release.countDown() // or a test that failed would hang here
      }
    }
  }

  // Waits until the standby on [client] has made its first two transactions: the registration, and
  // the claim that tells it whether it could take over
  private fun awaitStandingBy(client: HookedClient) =
    withClue("the standby didn't register and make a claim") {
      pollUntil(10.seconds) { client.txnCount.load() >= 2 } shouldBe true
    }

  init {
    "close() waits for a term won through the leader-key watch" {
      connectToEtcd(urls) { client ->
        val path = "$base/close-waits"
        client.deleteChildren(path)
        val releaseA = CountDownLatch(1)
        val a = LeaderSelector(client, path, blockingLeader(releaseA)).start()
        pollUntil(10.seconds) { a.isLeader } shouldBe true
        val termStarted = CountDownLatch(1)
        val termEnded = AtomicBoolean(false)
        val b =
          LeaderSelector(
            client,
            path,
            object : LeaderSelectorListenerAdapter() {
              override fun takeLeadership(selector: LeaderSelector) {
                termStarted.countDown()
                // 8 s of work that doesn't watch for the end of its term
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (System.nanoTime() < until) runCatching { Thread.sleep(100) }
                termEnded.store(true)
              }
            },
          ).start()
        releaseA.countDown()
        a.close() // B wins through the DELETE
        withClue("B never won") { termStarted.await(20, TimeUnit.SECONDS) shouldBe true }
        b.close()
        withClue("close() returned while the term was still running") { termEnded.load() shouldBe true }
        withClue("close() returned with the leader key still held") {
          client.getValue(ElectionPaths.leaderKey(path)).shouldBeNull()
        }
        client.deleteChildren(path)
      }
    }

    "a step-down can't start a second term while the first is unwinding" {
      connectToEtcd(urls) { client ->
        val path = "$base/no-reentry"
        client.deleteChildren(path)
        val entered = AtomicInt(0)
        val release = CountDownLatch(1)
        val selector =
          LeaderSelector(
            client,
            path,
            object : LeaderSelectorListenerAdapter() {
              override fun takeLeadership(selector: LeaderSelector) {
                entered.incrementAndFetch()
                while (release.count > 0) runCatching { release.await() } // slow to unwind
              }
            },
          ).start()
        pollUntil(10.seconds) { selector.isLeader } shouldBe true
        selector.stepDownFromLeadership(null) // the lease is lost...
        client.deleteKey(ElectionPaths.leaderKey(path)) // ...and etcd deleted the leader key
        Thread.sleep(3_000)
        withClue("a second term started on the same selector") { entered.load() shouldBe 1 }
        release.countDown()
        selector.close()
        client.deleteChildren(path)
      }
    }

    "close() returns when a step-down's interrupt lands during the term's cleanup" {
      connectToEtcd(urls) { client ->
        val path = "$base/late-interrupt"
        client.deleteChildren(path)
        val selector =
          LeaderSelector(
            client,
            path,
            object : LeaderSelectorListenerAdapter() {
              override fun takeLeadership(selector: LeaderSelector) {
                selector.waitUntilFinished()
              }

              // A step-down releases the term before it interrupts it, so the interrupt can
              // arrive once cleanup is under way. Deliver one there.
              override fun relinquishLeadership(selector: LeaderSelector) {
                Thread.currentThread().interrupt()
              }
            },
          ).start()
        pollUntil(10.seconds) { selector.isLeader } shouldBe true
        selector.stepDownFromLeadership(null)
        withClue("the candidacy never finished") { selector.waitOnLeadershipComplete(15.seconds) shouldBe true }
        withClue("close() hung") { finishesWithin(15) { selector.close() } shouldBe true }
        client.deleteChildren(path)
      }
    }

    "a step-down never interrupts the cleanup after takeLeadership returned" {
      connectToEtcd(urls) { client ->
        val path = "$base/no-late-interrupt"
        client.deleteChildren(path)
        val interruptedCleanups = AtomicInt(0)
        val steppedDown = Semaphore(0)
        val selector =
          LeaderSelector(
            client,
            path,
            object : LeaderSelectorListenerAdapter() {
              // Returns the instant the step-down releases the term, before it interrupts
              override fun takeLeadership(selector: LeaderSelector) {
                while (!selector.isFinished) Thread.onSpinWait()
              }

              override fun relinquishLeadership(selector: LeaderSelector) {
                try {
                  steppedDown.acquire()
                } catch (_: InterruptedException) {
                  interruptedCleanups.incrementAndFetch()
                }
              }
            },
          )
        repeat(100) {
          selector.start()
          pollUntil(10.seconds, 1.milliseconds) { selector.isLeader } shouldBe true
          Thread.sleep(2) // let takeLeadership start spinning
          selector.stepDownFromLeadership(null)
          steppedDown.release() // any interrupt has been sent by now
          selector.close()
        }
        withClue("step-downs interrupted a term's cleanup") { interruptedCleanups.load() shouldBe 0 }
        client.deleteChildren(path)
      }
    }

    "an election attempt that fails is retried, not dropped" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/retry"
        etcd.deleteChildren(path)
        val releaseA = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val a = LeaderSelector(etcd, path, blockingLeader(releaseA)).start()
        pollUntil(10.seconds) { a.isLeader } shouldBe true
        val client = HookedClient(etcd)
        val b = LeaderSelector(client, path, blockingLeader(releaseB), clientId = "retrying").start()
        awaitStandingBy(client)
        // B's claim when A's key goes fails once, as during an etcd blip
        client.beforeTxn.store { throw StatusRuntimeException(Status.UNAVAILABLE.withDescription("leader changed")) }
        releaseA.countDown()
        a.close()
        withClue("the failed attempt was never retried; the election stayed leaderless") {
          pollUntil(15.seconds) { b.isLeader } shouldBe true
        }
        releaseB.countDown()
        b.close()
        etcd.deleteChildren(path)
      }
    }

    "close() ends an election attempt that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val stages =
          mapOf<String, (HookedClient) -> CountDownLatch>(
            "read" to { it.unreachableFrom(it.beforeGet) },
            "grant" to { it.unreachableFrom(it.beforeLeaseGrant) },
            "claim" to { it.unreachableFrom(it.beforeTxn) },
          )
        stages.forEach { (stage, cutOff) ->
          val path = "$base/close-in-outage-$stage"
          etcd.deleteChildren(path)
          val releaseA = CountDownLatch(1)
          val a = LeaderSelector(etcd, path, blockingLeader(releaseA)).start()
          pollUntil(10.seconds) { a.isLeader } shouldBe true
          val client = HookedClient(etcd)
          val standby = LeaderSelector(client, path, LeaderSelectorListenerAdapter(), clientId = "standby").start()
          pollUntil(10.seconds) {
            LeaderSelector.getParticipants(etcd, path).any { it.clientId == "standby" }
          } shouldBe true
          Thread.sleep(500) // past the attempt made at start()
          val attempted = cutOff(client)
          releaseA.countDown()
          a.close() // the leader key goes, so the standby runs for leader
          withClue("$stage: the standby made no attempt") { attempted.await(10, TimeUnit.SECONDS) shouldBe true }
          Thread.sleep(200) // let the call go unanswered
          withClue("$stage: close() waited for the stuck attempt") {
            finishesWithin(10) { standby.close() } shouldBe true
          }
          withClue("$stage: ending the attempt was recorded as a failure") { standby.exceptions.shouldBeEmpty() }
          etcd.deleteChildren(path)
        }
      }
    }

    "close() ends a participant's registration that is stuck on an unreachable etcd" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/close-while-registering"
        etcd.deleteChildren(path)
        whileLed(etcd, path) {
          val client = HookedClient(etcd)
          val registering = client.unreachableFrom(client.beforeLeaseGrant)
          val standby = LeaderSelector(client, path, LeaderSelectorListenerAdapter()).start()
          registering.await(10, TimeUnit.SECONDS) shouldBe true
          Thread.sleep(200) // let the call go unanswered
          withClue("close() waited for the stuck registration") {
            finishesWithin(5) { standby.close() } shouldBe true
          }
          withClue("ending the registration was recorded as a failure") { standby.exceptions.shouldBeEmpty() }
        }
        etcd.deleteChildren(path)
      }
    }

    "close() of a leader doesn't wait for an unreachable etcd to revoke its leases" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/close-leader-in-outage"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        val leader = LeaderSelector(client, path, takeLeadershipBlock = { it.waitUntilFinished() }).start()
        pollUntil(10.seconds) { leader.isLeader } shouldBe true
        pollUntil(10.seconds) { LeaderSelector.getParticipants(etcd, path).isNotEmpty() } shouldBe true
        client.isUnreachable.store(true)
        // A revoke that etcd doesn't answer is pointless past the lease's TTL (2 s)
        withClue("close() waited for the revokes") { finishesWithin(8) { leader.close() } shouldBe true }
        withClue("the leases weren't revoked") { client.unansweredRevokes.load() shouldBe 2 }
        etcd.deleteChildren(path)
      }
    }

    "a candidate that may read but not write reports LOST, and leads once it may write" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/read-only"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        client.kvFaultStatus.store(Status.PERMISSION_DENIED)
        client.refuseTxns.store(true)
        val release = CountDownLatch(1)
        LeaderSelector(client, path, blockingLeader(release)).start().use { selector ->
          try {
            withClue("a candidate that can't lead reports ${selector.connectionState}") {
              pollUntil(10.seconds) { selector.connectionState == ConnectionState.LOST } shouldBe true
            }
            selector.isHealthy() shouldBe false
            client.refuseTxns.store(false) // the role is granted write access
            withClue("the candidate never recovered") { pollUntil(40.seconds) { selector.isLeader } shouldBe true }
            withClue("a leader reports ${selector.connectionState}") { selector.isHealthy() shouldBe true }
          } finally {
            release.countDown()
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "a standby reports LOST while it may only read, and recovers without a change of leader" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/read-only-standby"
        etcd.deleteChildren(path)
        whileLed(etcd, path) {
          val client = HookedClient(etcd)
          client.kvFaultStatus.store(Status.PERMISSION_DENIED)
          client.refuseTxns.store(true)
          // Tries again so soon that the wait below covers several attempts
          val quick = ResilienceConfig(watch = WatchResilience(RetryPolicy.bounded(1_000, 50.milliseconds)))
          LeaderSelector(client, path, LeaderSelectorListenerAdapter(), resilience = quick).start().use { standby ->
            withClue("a standby that can't take over reports ${standby.connectionState}") {
              pollUntil(10.seconds) { standby.connectionState == ConnectionState.LOST } shouldBe true
            }
            // The leader key's changes, and the reads that find it held, say nothing about writes
            etcd.deleteKey(ElectionPaths.leaderKey(path))
            etcd.putValue(ElectionPaths.leaderKey(path), "someone")
            Thread.sleep(500)
            withClue("reads alone made the standby look healthy") { standby.isHealthy() shouldBe false }
            client.refuseTxns.store(false) // the role is granted write access
            withClue("the standby stayed LOST, though it may write now") {
              pollUntil(40.seconds) { standby.isHealthy() } shouldBe true
            }
            // It registers on a thread of its own, which may be a retry behind the claim that made it healthy
            withClue("the standby isn't listed, though it may write now") {
              pollUntil(15.seconds) { LeaderSelector.getParticipants(etcd, path).size == 2 } shouldBe true
            }
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "a participant whose registration fails once is still listed" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/registration-retry"
        etcd.deleteChildren(path)
        whileLed(etcd, path) {
          val client = HookedClient(etcd)
          client.refuseTxns.store(true)
          LeaderSelector(client, path, LeaderSelectorListenerAdapter(), clientId = "listed").start().use {
            awaitStandingBy(client) // its registration has failed, and so has its claim
            client.refuseTxns.store(false)
            withClue("a brief failure left the participant out for good") {
              pollUntil(15.seconds) {
                LeaderSelector.getParticipants(etcd, path).any { it.clientId == "listed" }
              } shouldBe true
            }
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "a claim that fails because its lease expired isn't a refusal" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/lease-gone"
        etcd.deleteChildren(path)
        val releaseA = CountDownLatch(1)
        val a = LeaderSelector(etcd, path, blockingLeader(releaseA)).start()
        pollUntil(10.seconds) { a.isLeader } shouldBe true
        val client = HookedClient(etcd)
        val release = CountDownLatch(1)
        val states = CopyOnWriteArrayList<ConnectionState>()
        val b = LeaderSelector(client, path, blockingLeader(release), clientId = "next")
        b.addConnectionStateListener { new, _ -> states += new }
        b.start()
        awaitStandingBy(client)
        client.beforeTxn.store {
          throw StatusRuntimeException(Status.NOT_FOUND.withDescription("etcdserver: requested lease not found"))
        }
        releaseA.countDown()
        a.close()
        pollUntil(20.seconds) { b.isLeader } shouldBe true
        withClue("an expired lease was reported as a lost connection") {
          (ConnectionState.LOST in states) shouldBe false
        }
        release.countDown()
        b.close()
        etcd.deleteChildren(path)
      }
    }

    "start() returns on a single-thread executor" {
      connectToEtcd(urls) { client ->
        val path = "$base/one-thread"
        client.deleteChildren(path)
        val pool = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        val selector = LeaderSelector(client, path, LeaderSelectorListenerAdapter(), userExecutor = pool)
        try {
          withClue("start() hung on a single-thread executor") { finishesWithin(10) { selector.start() } shouldBe true }
        } finally {
          finishesWithin(10) { selector.close() }
          pool.shutdownNow()
        }
        client.deleteChildren(path)
      }
    }

    "start() on a closed client fails instead of hanging" {
      val closed = connectToEtcd(urls)
      closed.close()
      val selector = LeaderSelector(closed, "$base/closed-client", LeaderSelectorListenerAdapter())
      var outcome: Result<LeaderSelector>? = null
      withClue("start() hung on a closed client") {
        finishesWithin(10) { outcome = runCatching { selector.start() } } shouldBe true
      }
      (outcome!!.isFailure) shouldBe true
    }

    "a start() rejected by its executor leaves the selector closable" {
      connectToEtcd(urls) { client ->
        val pool = Executors.newFixedThreadPool(3)
        pool.shutdown()
        val selector = LeaderSelector(client, "$base/rejected", LeaderSelectorListenerAdapter(), userExecutor = pool)
        (runCatching { selector.start() }.isFailure) shouldBe true
        withClue("close() hung after a rejected start()") { finishesWithin(5) { selector.close() } shouldBe true }
      }
    }

    "the selector, observer, and flow anchor their leader-key watches" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/anchored"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        val leaderKey = ElectionPaths.leaderKey(path)

        fun lastLeaderWatchRevision() = client.watchOptions.last { (key, _) -> key == leaderKey }.second.revision

        val release = CountDownLatch(1)
        LeaderSelector(client, path, blockingLeader(release)).start().use {
          try {
            withClue("the selector's leader watch isn't anchored") { lastLeaderWatchRevision() shouldBeGreaterThan 0L }
            LeaderObserver(client, path).start().use {
              withClue("the observer's leader watch isn't anchored") {
                lastLeaderWatchRevision() shouldBeGreaterThan 0L
              }
            }
            runBlocking { client.leadershipAsFlow(path).first() }
            withClue("leadershipAsFlow's leader watch isn't anchored") {
              lastLeaderWatchRevision() shouldBeGreaterThan 0L
            }
          } finally {
            release.countDown() // let the term end, or close() waits for it
          }
        }
        etcd.deleteChildren(path)
      }
    }
  }
}
