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

import io.etcd.jetcd.Client
import io.etcd.jetcd.Lease
import io.etcd.jetcd.lease.LeaseGrantResponse
import io.etcd.jetcd.lease.LeaseKeepAliveResponse
import io.etcd.jetcd.support.CloseableClient
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Unit tests for [SelfHealingKeepAlive]. jetcd's [Lease] is mocked (in the style of
 * [FailingLeaseMocks]) so tests can drive the captured keep-alive [StreamObserver]:
 * jetcd reports lease expiry via `onCompleted` (deadline passed unrenewed) or
 * `onError(NOT_FOUND "requested lease not found")`, and transient stream failures
 * via other `onError`s — exactly what these tests simulate. No etcd needed.
 */
class SelfHealingKeepAliveTests : StringSpec() {
  private class HealMocks {
    val observers = CopyOnWriteArrayList<StreamObserver<LeaseKeepAliveResponse>>()
    val registrations = CopyOnWriteArrayList<CloseableClient>()
    private val nextId = AtomicLong(100)

    /** Heal-path grant calls that should fail before one succeeds. */
    val grantFailures = AtomicInt(0)

    private fun granted(): CompletableFuture<LeaseGrantResponse> =
      CompletableFuture.completedFuture(grantedLease(nextId.fetchAndIncrement()))

    val lease: Lease =
      mockk {
        every { grant(any()) } answers { granted() }
        every { grant(any(), any(), any()) } answers {
          if (grantFailures.fetchAndDecrement() > 0) {
            CompletableFuture.failedFuture(IllegalStateException("grant refused"))
          } else {
            granted()
          }
        }
        every { keepAlive(any(), any()) } answers {
          observers += secondArg<StreamObserver<LeaseKeepAliveResponse>>()
          mockk<CloseableClient>(relaxed = true).also { registrations += it }
        }
        every { keepAliveOnce(any()) } returns CompletableFuture.failedFuture(leaseNotFound())
        every { revoke(any()) } returns CompletableFuture.completedFuture(mockk())
      }

    val client: Client = mockk { every { leaseClient } returns lease }

    fun hasRevoked(leaseId: Long): Boolean = runCatching { verify { lease.revoke(leaseId) } }.isSuccess
  }

  private fun quickHeals() = LeaseResilience(RetryPolicy.bounded(maxAttempts = 5, delay = 10.milliseconds))

  init {
    "the first renewal after a transient error reports the lease restored" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }.use {
        val observer = mocks.observers.first()
        observer.onError(RuntimeException("stream reset")) // transient: jetcd restarts the stream
        observer.onNext(mockk(relaxed = true))
        observer.onNext(mockk(relaxed = true))
        pollUntil(5.seconds) { events.size == 2 } shouldBe true
        (events[0] is LeaseEvent.Suspended) shouldBe true
        events[1] shouldBe LeaseEvent.Restored(100L, 100L)
      }
    }

    "re-grants and re-establishes after keep-alive completion" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      val establishedIds = CopyOnWriteArrayList<Long>()
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { lease ->
        establishedIds += lease.id
        true
      }.use { healer ->
        healer.currentLeaseId shouldBe 100L
        healer.isHealthy shouldBe true

        // jetcd's DeadLine service fires onCompleted when the lease outlives its TTL unrenewed
        mocks.observers.first().onCompleted()

        pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
        establishedIds shouldBe [100L, 101L]
        healer.currentLeaseId shouldBe 101L
        healer.isHealthy shouldBe true
        mocks.registrations.size shouldBe 2

        val expired = events.filterIsInstance<LeaseEvent.Expired>().first()
        expired.leaseId shouldBe 100L
        val restored = events.filterIsInstance<LeaseEvent.Restored>().first()
        restored.oldLeaseId shouldBe 100L
        restored.newLeaseId shouldBe 101L
      }
    }

    "keep-alive lease transitions increment the keep-alive metric" {
      val mocks = HealMocks()
      val kinds = CopyOnWriteArrayList<String>()
      val metrics =
        object : EtcdMetrics {
          override fun incrementKeepAlive(
            kind: String,
            leaseId: Long,
          ) {
            kinds += kind
          }
        }
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals().withMetrics(metrics), null) { true }
        .use {
          mocks.observers.first().onCompleted() // expiry → heal → restore
          pollUntil(10.seconds) { kinds.contains("restored") } shouldBe true
          kinds shouldContain "expired"
        }
    }

    "NOT_FOUND stream error heals like an expiry" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()

      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }
        .use { healer ->
          mocks.observers.first().onError(leaseNotFound())
          pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
          healer.currentLeaseId shouldBe 101L
        }
    }

    "transient stream errors report Suspended without healing" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()

      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }
        .use { healer ->
          mocks.observers.first().onError(IllegalStateException("connection reset"))
          pollUntil(5.seconds) { events.any { it is LeaseEvent.Suspended } } shouldBe true
          Thread.sleep(100)
          events.none { it is LeaseEvent.Expired } shouldBe true
          healer.currentLeaseId shouldBe 100L // no re-grant
          mocks.registrations.size shouldBe 1
        }
    }

    "establish returning false on heal emits Failed and stops" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      val calls = AtomicInt(0)

      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) {
        calls.incrementAndFetch() == 1 // initial establish succeeds; heals decline
      }.use { healer ->
        mocks.observers.first().onCompleted()
        pollUntil(10.seconds) { events.any { it is LeaseEvent.Failed } } shouldBe true
        Thread.sleep(100)
        events.none { it is LeaseEvent.Restored } shouldBe true
        healer.isHealthy shouldBe false
      }
    }

    "heal attempts retry grant failures under the policy" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      mocks.grantFailures.store(2)

      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }
        .use { healer ->
          mocks.observers.first().onCompleted()
          pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
          healer.currentLeaseId shouldBe 101L
        }
    }

    "policy exhaustion emits Failed" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      mocks.grantFailures.store(Int.MAX_VALUE)
      val resilience = LeaseResilience(RetryPolicy.bounded(maxAttempts = 2, delay = 10.milliseconds))

      mocks.client.selfHealingKeepAlive(2.seconds, resilience, { events += it }) { true }
        .use {
          mocks.observers.first().onCompleted()
          pollUntil(10.seconds) { events.any { it is LeaseEvent.Failed } } shouldBe true
          events.none { it is LeaseEvent.Restored } shouldBe true
        }
    }

    "close during healing cancels further attempts" {
      val mocks = HealMocks()
      val events = CopyOnWriteArrayList<LeaseEvent>()
      mocks.grantFailures.store(Int.MAX_VALUE)
      val resilience = LeaseResilience(RetryPolicy.bounded(maxAttempts = 1000, delay = 20.milliseconds))

      val healer = mocks.client.selfHealingKeepAlive(2.seconds, resilience, { events += it }) { true }
      mocks.observers.first().onCompleted()
      pollUntil(5.seconds) { events.any { it is LeaseEvent.Expired } } shouldBe true
      healer.close()

      Thread.sleep(200)
      val grantsAtClose = mocks.grantFailures.load()
      Thread.sleep(300)
      // grantFailures decrements once per heal-grant attempt; no movement = no attempts
      (mocks.grantFailures.load() >= grantsAtClose - 1) shouldBe true
      events.none { it is LeaseEvent.Restored } shouldBe true
    }

    "close() ends a heal attempt that etcd isn't answering, and reports no abandoned heal" {
      listOf("keepAliveOnce", "grant", "establish").forEach { unanswered ->
        val mocks = HealMocks()
        val asked = CountDownLatch(1)
        when (unanswered) {
          "grant" -> {
            every { mocks.lease.grant(any(), any(), any()) } answers {
              asked.countDown()
              CompletableFuture()
            }
          }

          "keepAliveOnce" -> {
            every { mocks.lease.keepAliveOnce(any()) } answers {
              asked.countDown()
              CompletableFuture()
            }
          }
        }
        val established = AtomicInt(0)
        val events = CopyOnWriteArrayList<LeaseEvent>()
        val once = LeaseResilience(RetryPolicy.bounded(maxAttempts = 1, delay = 1.milliseconds))
        val keepAlive =
          mocks.client.recipeKeepAlive(2.seconds, once, { events += it }, RpcResilience.DEFAULT) { _, rpc ->
            if (established.incrementAndFetch() > 1) {
              asked.countDown()
              awaitRpc(rpc, "establish", CompletableFuture<Unit>()) // the heal's own write
            }
            true
          }
        mocks.observers.first().onCompleted()
        asked.await(5, TimeUnit.SECONDS) shouldBe true
        val elapsed = measureTime { keepAlive.close() }
        withClue("$unanswered: close() took $elapsed") { elapsed shouldBeLessThan 2.seconds }
        withClue("$unanswered: events") { events.map { it::class } shouldBe listOf(LeaseEvent.Expired::class) }
      }
    }

    "initial establish returning false aborts and revokes the lease" {
      val mocks = HealMocks()

      shouldThrow<EtcdRecipeRuntimeException> {
        mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), null) { false }
      }
      verify { mocks.lease.revoke(100L) }
    }

    // A declining hook already revoked; a hook that *throws* used to escape start()
    // with the lease still held, stranding it in etcd until its TTL ran out.
    "initial establish that throws aborts and revokes the lease" {
      val mocks = HealMocks()

      shouldThrow<IllegalStateException> {
        mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), null) { error("establish blew up") }
      }
      verify { mocks.lease.revoke(100L) }
    }

    "close revokes the current lease best-effort" {
      val mocks = HealMocks()
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), null) { true }.close()
      verify { mocks.lease.revoke(100L) }
      verify { mocks.registrations.first().close() }
    }

    "close() revokes the lease at once, even while a lease listener is busy, and then waits for the listener" {
      val mocks = HealMocks()
      val busy = CountDownLatch(1)
      val done = CountDownLatch(1)
      val listener =
        LeaseListener {
          busy.countDown()
          done.await()
        }
      val keepAlive = mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), listener) { true }
      mocks.observers.first().onError(IllegalStateException("connection reset"))
      busy.awaitOrFail(10.seconds, "the listener")
      val closed = inBackground { keepAlive.close() }
      withClue("the revoke waited for the listener") {
        pollUntil(3.seconds) { mocks.hasRevoked(100L) } shouldBe true
      }
      withClue("close() didn't wait for the listener") { closed.isDone shouldBe false }
      done.countDown()
      closed.get(10, TimeUnit.SECONDS).getOrThrow()
    }

    "a heal that close() overtakes gives up the lease it granted" {
      val mocks = HealMocks()
      val establishing = CountDownLatch(1)
      val closing = CountDownLatch(1)
      val keepAlive =
        mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), null) { lease ->
          if (lease.id == 101L) {
            establishing.countDown()
            closing.await()
          }
          true
        }
      mocks.observers.first().onCompleted()
      establishing.awaitOrFail(10.seconds, "the heal")
      val closed = inBackground { keepAlive.close() }
      pollUntil(3.seconds) { mocks.hasRevoked(100L) } shouldBe true
      closing.countDown()
      closed.get(10, TimeUnit.SECONDS).getOrThrow()
      mocks.hasRevoked(101L) shouldBe true
      withClue("the healed lease was renewed after close()") { mocks.registrations.size shouldBe 1 }
    }

    // start() revokes the lease when the hook throws; the heal path did not, so a CAS
    // that committed but timed out left its key bound to a lease nobody renews, which
    // then expired and took the key with it.
    "a heal whose establish hook throws revokes the lease it granted" {
      val mocks = HealMocks()
      val establishCalls = AtomicInt(0)
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), null) {
        if (establishCalls.incrementAndFetch() == 1) true else error("establish txn timed out")
      }.use {
        mocks.observers.first().onCompleted()
        pollUntil(10.seconds) { establishCalls.load() >= 2 } shouldBe true
        pollUntil(10.seconds) { mocks.hasRevoked(101L) } shouldBe true
      }
    }

    // jetcd's onCompleted comes from its own client-side deadline, not from etcd: after
    // an etcd leader change the new leader extends every lease, so the lease and its keys
    // can still be alive. Re-granting then made the establish CAS lose to the instance's
    // own key, and the old lease lapsed unrenewed; the lease must simply be renewed again.
    "a lease jetcd gave up on but etcd still holds is renewed again, not re-granted" {
      val mocks = HealMocks()
      every { mocks.lease.keepAliveOnce(100L) } returns
        CompletableFuture.completedFuture(mockk<LeaseKeepAliveResponse> { every { ttl } returns 5L })
      val events = CopyOnWriteArrayList<LeaseEvent>()
      val establishCalls = AtomicInt(0)
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) {
        establishCalls.incrementAndFetch()
        true
      }.use { healer ->
        mocks.observers.first().onCompleted()
        pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
        val restored = events.filterIsInstance<LeaseEvent.Restored>().first()
        restored.oldLeaseId shouldBe 100L
        restored.newLeaseId shouldBe 100L
        healer.currentLeaseId shouldBe 100L
        healer.isHealthy shouldBe true
        establishCalls.load() shouldBe 1
        mocks.registrations.size shouldBe 2
        verify(exactly = 0) { mocks.lease.grant(any(), any(), any()) }
      }
    }

    // Without an answer the lease may still be alive, and a re-grant's establish hook would
    // then lose to the recipe's own live key, which ends healing for good.
    "a heal that can't learn whether the lease is alive asks again instead of re-granting" {
      val mocks = HealMocks()
      val unanswered = CompletableFuture.failedFuture<LeaseKeepAliveResponse>(
        StatusRuntimeException(Status.UNAVAILABLE.withDescription("no leader")),
      )
      val alive = CompletableFuture.completedFuture(mockk<LeaseKeepAliveResponse> { every { ttl } returns 2L })
      every { mocks.lease.keepAliveOnce(100L) } returnsMany listOf(unanswered, unanswered, alive)
      val events = CopyOnWriteArrayList<LeaseEvent>()
      mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }.use { healer ->
        mocks.observers.first().onCompleted()
        pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
        healer.currentLeaseId shouldBe 100L
        verify(exactly = 0) { mocks.lease.grant(any(), any(), any()) }
      }
    }

    "only a refusal that would never change counts as a lease that is gone" {
      fun healedLeaseAfter(status: Status): Long {
        val mocks = HealMocks()
        val failed = CompletableFuture.failedFuture<LeaseKeepAliveResponse>(StatusRuntimeException(status))
        val alive = CompletableFuture.completedFuture(mockk<LeaseKeepAliveResponse> { every { ttl } returns 2L })
        every { mocks.lease.keepAliveOnce(100L) } returnsMany listOf(failed, alive)
        val events = CopyOnWriteArrayList<LeaseEvent>()
        return mocks.client.selfHealingKeepAlive(2.seconds, quickHeals(), { events += it }) { true }.use { healer ->
          mocks.observers.first().onCompleted()
          pollUntil(10.seconds) { events.any { it is LeaseEvent.Restored } } shouldBe true
          healer.currentLeaseId
        }
      }
      listOf(Status.CANCELLED, Status.UNKNOWN, Status.ABORTED, Status.RESOURCE_EXHAUSTED).forEach { status ->
        withClue("${status.code} doesn't say the lease is gone, yet it was replaced") {
          healedLeaseAfter(status) shouldBe 100L
        }
      }
      withClue("the right to renew it is gone for good") { healedLeaseAfter(Status.PERMISSION_DENIED) shouldBe 101L }
    }
  }
}
