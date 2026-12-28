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

package io.etcd.recipes.common

import io.etcd.jetcd.common.exception.ErrorCode
import io.etcd.jetcd.common.exception.EtcdExceptionFactory
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.atomics.AtomicReference

/**
 * The re-read a parked waiter depends on after its watch recovered ([recheckUntilAnswered]): it is
 * repeated until etcd answers. When the retry policy gives up, the wait fails only if the event it
 * waits for may be lost.
 */
class RecheckTests : StringSpec() {
  private val resumed = WatchRecoveryEvent.Resubscribed("/k", resumeRevision = 5L)
  private val startedOver = WatchRecoveryEvent.Resubscribed("/k", resumeRevision = 0L)
  private val resynced = WatchRecoveryEvent.Resynced("/k", compactRevision = 3L, anchorRevision = 9L)
  private val unavailable = StatusRuntimeException(Status.UNAVAILABLE)

  /** A waiter's re-read, whose first reads fail with [failures], under a policy that never retries. */
  private class Waiter(
    private vararg val failures: Throwable,
  ) {
    val latch = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>(null)
    val reported = CopyOnWriteArrayList<Throwable>()
    var reads = 0

    fun recheckAfter(recovery: WatchRecoveryEvent) =
      apply {
        recheckUntilAnswered(RetryPolicy.never, recovery, latch, failure, { reported += it }) {
          failures.getOrNull(reads++)?.let { throw it }
          true
        }
      }
  }

  init {
    "after a recovery that lost nothing, the re-read goes on although the policy gave up" {
      val waiter = Waiter(unavailable, unavailable).recheckAfter(resumed)
      waiter.reads shouldBe 3
      waiter.failure.load() shouldBe null
      waiter.latch.count shouldBe 0L
      waiter.reported shouldHaveSize 1
    }

    "after a recovery that may have lost the event, the wait fails once the policy gave up" {
      listOf(startedOver, resynced).forEach { recovery ->
        val waiter = Waiter(unavailable).recheckAfter(recovery)
        waiter.reads shouldBe 1
        waiter.failure.load() shouldBe unavailable
        waiter.latch.count shouldBe 0L
      }
    }

    "a closed client fails the wait whatever the recovery" {
      val closed =
        listOf(
          EtcdRecipeRuntimeException("get failed", RejectedExecutionException("event executor terminated")),
          EtcdExceptionFactory.newClosedWatchClientException(),
        )
      closed.forEach { cause ->
        val waiter = Waiter(cause).recheckAfter(resumed)
        waiter.reads shouldBe 1
        waiter.failure.load() shouldBe cause
      }
    }

    "a call that a proxy cancelled isn't taken for a closed client" {
      val cancelled =
        listOf(
          StatusRuntimeException(Status.CANCELLED.withDescription("RST_STREAM closed stream")),
          EtcdExceptionFactory.newEtcdException(ErrorCode.CANCELLED, "RST_STREAM closed stream"),
        )
      cancelled.forEach { cause -> Waiter(cause).recheckAfter(resumed).failure.load() shouldBe null }
    }

    "a re-read that the waiter's close() ended is no failure" {
      Waiter(EtcdRecipeRuntimeException("read failed", RpcEndedException())).recheckAfter(startedOver).run {
        reads shouldBe 1
        reported shouldHaveSize 0
        failure.load() shouldBe null
        latch.count shouldBe 1L
      }
    }

    "a re-read that ran out of the waiter's time ends quietly" {
      val waiter = Waiter(DeadlinePassedException(unavailable)).recheckAfter(resynced)
      waiter.reads shouldBe 1
      waiter.failure.load() shouldBe null
      waiter.reported shouldHaveSize 0
    }
  }
}
