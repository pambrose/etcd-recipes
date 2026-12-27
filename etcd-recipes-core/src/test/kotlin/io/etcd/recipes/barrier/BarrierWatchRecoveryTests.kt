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

import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.KV
import io.etcd.jetcd.KeyValue
import io.etcd.jetcd.Watch
import io.etcd.jetcd.kv.GetResponse
import io.etcd.jetcd.options.WatchOption
import io.etcd.jetcd.watch.WatchEvent
import io.etcd.jetcd.watch.WatchResponse
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.pollUntil
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Drives a parked [DistributedBarrier.waitOnBarrier] through a fatal watch death with
 * a mocked jetcd [Client]. A barrier DELETE that happened while the watch stream was
 * dead must release the waiter after recovery; an abandoned recovery must fail the
 * wait instead of parking it until timeout.
 */
class BarrierWatchRecoveryTests : StringSpec() {
  /**
   * The barrier's presence is probed by reads of its key. The first [presentProbes] probes
   * report the barrier present; later ones report it absent. Probe [failedProbe] fails.
   */
  private class BarrierMocks(
    private val presentProbes: Int,
    private val failedProbe: Int = -1,
  ) {
    val listeners = CopyOnWriteArrayList<Watch.Listener>()
    val options = CopyOnWriteArrayList<WatchOption>()
    private val probeCount = AtomicInt(0)

    val client: Client =
      mockk {
        every { kvClient } returns
          mockk<KV> {
            every { get(any<ByteSequence>(), any()) } answers {
              val probe = probeCount.incrementAndFetch()
              if (probe == failedProbe) {
                CompletableFuture.failedFuture(IllegalStateException("etcd unavailable again"))
              } else {
                CompletableFuture.completedFuture(
                  mockk<GetResponse> {
                    every { kvs } returns emptyList()
                    every { isMore } returns false
                    every { count } returns if (probe <= presentProbes) 1L else 0L
                    every { header } returns mockk { every { revision } returns OBSERVED_REV }
                  },
                )
              }
            }
          }
        every { watchClient } returns
          mockk<Watch> {
            every { watch(any<ByteSequence>(), any<WatchOption>(), any<Watch.Listener>()) } answers {
              options += secondArg<WatchOption>()
              listeners += thirdArg<Watch.Listener>()
              mockk<Watch.Watcher>(relaxed = true)
            }
          }
      }

    companion object {
      /** Revision the presence probe observes the barrier at; the watch must anchor at +1. */
      const val OBSERVED_REV = 100L
    }
  }

  // A response with the deletion of [deletedKey], or no events
  private fun watchResponse(deletedKey: String? = null): WatchResponse =
    mockk {
      every { isCreatedNotify } returns false
      every { header } returns mockk { every { revision } returns BarrierMocks.OBSERVED_REV + 5 }
      every { events } returns
        listOfNotNull(deletedKey).map { deleted ->
          mockk<WatchEvent> {
            every { eventType } returns WatchEvent.EventType.DELETE
            every { keyValue } returns
              mockk<KeyValue> {
                every { key } returns deleted.asByteSequence
                every { modRevision } returns BarrierMocks.OBSERVED_REV + 6
              }
          }
        }
    }

  private fun Watch.Listener.die() {
    onError(RuntimeException("fatal watch error"))
    onCompleted()
  }

  init {
    "waitOnBarrier anchors its DELETE-watch at the observed-present revision" {
      // The presence probe saw the barrier set at OBSERVED_REV; a DELETE landing before
      // the watch goes live would be lost by an un-anchored watch. The watch must start
      // at OBSERVED_REV + 1 so the release is (re)delivered.
      val mocks = BarrierMocks(presentProbes = Int.MAX_VALUE) // stays present → parks until timeout
      DistributedBarrier(mocks.client, "/barrier/recovery").use { barrier ->
        barrier.waitOnBarrier(500.milliseconds)
        mocks.options.size shouldBe 1
        mocks.options.first().revision shouldBe BarrierMocks.OBSERVED_REV + 1
        mocks.options.first().isNoPut shouldBe true
      }
    }

    "waiter releases after recovery when the barrier DELETE happened during the outage" {
      // Probe #1 (presence at wait start): present. Later probes (recovery recheck): absent.
      val mocks = BarrierMocks(presentProbes = 1)
      val released = AtomicReference<Boolean?>(null)
      val error = AtomicReference<Throwable?>(null)

      DistributedBarrier(mocks.client, "/barrier/recovery").use { barrier ->
        val waiter =
          thread(name = "barrier-waiter") {
            try {
              released.store(barrier.waitOnBarrier(1.minutes))
            } catch (e: Throwable) {
              error.store(e)
            }
          }

        pollUntil(5.seconds) { mocks.listeners.size == 1 } shouldBe true
        mocks.listeners.first().die()

        pollUntil(10.seconds) { released.load() != null || error.load() != null } shouldBe true
        error.load() shouldBe null
        released.load() shouldBe true
        waiter.join(5_000)
      }
    }

    "waiter releases although the first re-probe after a recovery fails" {
      // Probe #1 (wait start): present. #2 (the recovery recheck) fails. Later ones: absent.
      val mocks = BarrierMocks(presentProbes = 1, failedProbe = 2)
      val released = AtomicReference<Boolean?>(null)
      DistributedBarrier(mocks.client, "/barrier/recovery").use { barrier ->
        val waiter = thread(isDaemon = true) { released.store(barrier.waitOnBarrier(1.minutes)) }
        pollUntil(5.seconds) { mocks.listeners.size == 1 } shouldBe true
        mocks.listeners.first().die()
        pollUntil(10.seconds) { released.load() != null } shouldBe true
        released.load() shouldBe true
        waiter.join(5_000)
      }
    }

    "a failed re-probe after a reconnect that lost nothing doesn't fail the wait" {
      // Recovery disabled, and jetcd resumes the watch by itself. Probe #1 (wait start): present;
      // #2 (the re-probe) fails; later ones: present until the barrier is lifted.
      val mocks = BarrierMocks(presentProbes = Int.MAX_VALUE, failedProbe = 2)
      val outcome = AtomicReference<Result<Boolean>?>(null)
      DistributedBarrier(mocks.client, "/barrier/recovery", resilience = ResilienceConfig.DISABLED).use { barrier ->
        val waiter = thread(isDaemon = true) { outcome.store(runCatching { barrier.waitOnBarrier(1.minutes) }) }
        pollUntil(5.seconds) { mocks.listeners.size == 1 } shouldBe true
        mocks.listeners.first().onError(RuntimeException("connection reset"))
        mocks.listeners.first().onNext(watchResponse()) // the stream is back
        pollUntil(5.seconds) { barrier.hasExceptions } shouldBe true // the failed re-probe
        Thread.sleep(300)
        withClue("the wait ended early: ${outcome.load()}") { outcome.load() shouldBe null }

        mocks.listeners.first().onNext(watchResponse(deletedKey = "/barrier/recovery"))
        pollUntil(10.seconds) { outcome.load() != null } shouldBe true
        outcome.load() shouldBe Result.success(true)
        waiter.join(5_000)
      }
    }

    "waiter fails fast when watch recovery is abandoned" {
      // Barrier stays present; recovery disabled: the wait must error, not park.
      val mocks = BarrierMocks(presentProbes = Int.MAX_VALUE)
      val released = AtomicReference<Boolean?>(null)
      val error = AtomicReference<Throwable?>(null)

      DistributedBarrier(
        mocks.client,
        "/barrier/recovery",
        resilience = ResilienceConfig.DISABLED,
      ).use { barrier ->
        val waiter =
          thread(name = "barrier-waiter") {
            try {
              released.store(barrier.waitOnBarrier(1.minutes))
            } catch (e: Throwable) {
              error.store(e)
            }
          }

        pollUntil(5.seconds) { mocks.listeners.size == 1 } shouldBe true
        mocks.listeners.first().die()

        pollUntil(10.seconds) { error.load() != null } shouldBe true
        error.load().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
        released.load() shouldBe null
        waiter.join(5_000)
      }
    }
  }
}
