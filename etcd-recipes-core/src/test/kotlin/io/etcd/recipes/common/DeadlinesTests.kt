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

import io.etcd.recipes.coroutines.suspendRetryRpc
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * An RPC budget bounded by a deadline ([within]) bounds every attempt by the time left when that
 * attempt starts. Sizing it once, when the budget was made, let a retry, or a later call under
 * the same budget, run for the whole of the original time again.
 */
class DeadlinesTests : StringSpec() {
  private fun unavailable() = StatusRuntimeException(Status.UNAVAILABLE.withDescription("no leader"))

  // Fails its first call after [delay]; later ones are never answered
  private class FailsThenHangs(
    private val delay: Duration,
    private val failure: Throwable,
  ) {
    val calls = AtomicInt(0)

    fun call(): CompletableFuture<String> {
      if (calls.incrementAndFetch() > 1) return CompletableFuture()
      Thread.sleep(delay.inWholeMilliseconds)
      return CompletableFuture.failedFuture(failure)
    }
  }

  private fun deadlineIn(timeout: Duration) = TimeSource.Monotonic.markNow() + timeout

  init {
    "a retry gets only the time that is left" {
      val etcd = FailsThenHangs(1_500.milliseconds, unavailable())
      val elapsed =
        measureTime {
          val rpc = RpcResilience.DEFAULT.within(deadlineIn(2.seconds))
          shouldThrow<EtcdRecipeRuntimeException> { retryRpc(rpc, "read") { etcd.call() } }
        }
      etcd.calls.load() shouldBe 2
      withClue("the retry started over with the whole 2 s") { elapsed shouldBeLessThan 3.seconds }
    }

    "a suspending retry gets only the time that is left" {
      val etcd = FailsThenHangs(1_500.milliseconds, unavailable())
      val elapsed =
        measureTime {
          val rpc = RpcResilience.DEFAULT.within(deadlineIn(2.seconds))
          shouldThrow<EtcdRecipeRuntimeException> { runBlocking { suspendRetryRpc(rpc, "read") { etcd.call() } } }
        }
      etcd.calls.load() shouldBe 2
      withClue("the retry started over with the whole 2 s") { elapsed shouldBeLessThan 3.seconds }
    }

    "a later call under the same budget gets only the time that is left, but never less than the minimum" {
      val rpc = RpcResilience.DEFAULT.within(deadlineIn(2.seconds), minAttempt = 300.milliseconds)
      Thread.sleep(1_500)
      val second = measureTime { runCatching { awaitRpc(rpc, "second", CompletableFuture<String>()) } }
      withClue("a call made 1.5 s into the 2 s took $second") { second shouldBeLessThan 1_200.milliseconds }
      val third = measureTime { runCatching { awaitRpc(rpc, "third", CompletableFuture<String>()) } }
      withClue("a call made at the deadline took $third") {
        (third >= 250.milliseconds) shouldBe true
        third shouldBeLessThan 1_200.milliseconds
      }
    }

    "a bounded budget keeps its deadline when its metrics are replaced" {
      val rpc = RpcResilience.DEFAULT.within(deadlineIn(300.milliseconds)).withMetrics(EtcdMetrics.NoOp)
      val elapsed = measureTime { runCatching { awaitRpc(rpc, "call", CompletableFuture<String>()) } }
      elapsed shouldBeLessThan 3.seconds
    }

    "a cleanup budget covers all of the cleanup, its retries and later calls included" {
      val retried =
        measureTime {
          val rpc = RpcResilience.DEFAULT.forCleanup(1.seconds)
          runCatching { retryRpc(rpc, "retried") { CompletableFuture<String>() } }
        }
      withClue("the retries went on for $retried after a 1 s lease was gone") { retried shouldBeLessThan 2.seconds }

      val twoCalls =
        measureTime {
          val rpc = RpcResilience.DEFAULT.forCleanup(1.seconds)
          repeat(2) { runCatching { awaitRpc(rpc, "call", CompletableFuture<String>()) } }
        }
      withClue("two calls took $twoCalls to give up a 1 s lease") { twoCalls shouldBeLessThan 1_800.milliseconds }
    }

    "a budget with a second deadline keeps the first" {
      val rpc = RpcResilience.DEFAULT.within(deadlineIn(300.milliseconds)).within(deadlineIn(5.seconds))
      val elapsed = measureTime { runCatching { awaitRpc(rpc, "call", CompletableFuture<String>()) } }
      elapsed shouldBeLessThan 3.seconds
    }

    "no deadline leaves the budget alone" {
      (RpcResilience.DEFAULT.within(null) === RpcResilience.DEFAULT) shouldBe true
    }
  }
}
