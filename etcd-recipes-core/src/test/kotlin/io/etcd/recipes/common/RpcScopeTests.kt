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

import io.etcd.jetcd.Client
import io.etcd.jetcd.Lease
import io.etcd.jetcd.lease.LeaseRevokeResponse
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * An [RpcScope] ends the RPCs that run under it: the one in progress, the pause before a retry, and
 * any made later. What cleans up after them runs outside it, but for no longer than the lease
 * involved could still matter.
 */
class RpcScopeTests : StringSpec() {
  private val rpcScope = RpcScope()
  private val rpc = RpcResilience.DEFAULT.until(rpcScope)

  // Ends [rpcScope] once [call] is under way; what the call then failed with, and how long it took
  private fun endDuring(call: () -> Any): Throwable {
    rpcScope.reopen()
    val outcome = AtomicReference<Result<Any>?>(null)
    val worker = thread(isDaemon = true) { outcome.store(runCatching(call)) }
    Thread.sleep(300)
    withClue("the call was over before its scope ended: ${outcome.load()}") { outcome.load() shouldBe null }
    val elapsed =
      measureTime {
        rpcScope.end()
        worker.join(TimeUnit.SECONDS.toMillis(10))
      }
    withClue("the call outlived its scope by $elapsed") { elapsed shouldBeLessThan 2.seconds }
    return outcome.load()!!.exceptionOrNull()!!
  }

  init {
    "ending a scope ends the RPC in progress, without a retry" {
      val calls = AtomicInt(0)
      val future = CompletableFuture<String>()
      val e =
        endDuring {
          retryRpc(rpc, "read") {
            calls.incrementAndFetch()
            future
          }
        }
      e.isRpcEnded() shouldBe true
      (e is EtcdRecipeRuntimeException) shouldBe true
      calls.load() shouldBe 1
      future.isCancelled shouldBe true
    }

    "ending a scope ends a write in progress, which may still have committed" {
      val e = endDuring { awaitRpc(rpc, "write", CompletableFuture<String>()) }
      e.isRpcEnded() shouldBe true
      withClue("an ended write was taken for one that didn't happen") { e.isRefusal() shouldBe false }
    }

    "ending a scope ends the pause before a retry" {
      val slow = RpcResilience(RetryPolicy.bounded(3, 60.seconds)).until(rpcScope)
      val calls = AtomicInt(0)
      val e =
        endDuring {
          retryRpc(slow, "read") {
            calls.incrementAndFetch()
            CompletableFuture.failedFuture<String>(StatusRuntimeException(Status.UNAVAILABLE))
          }
        }
      e.isRpcEnded() shouldBe true
      calls.load() shouldBe 1
    }

    "a pause that nothing ends lasts as long as it should" {
      rpcScope.reopen()
      measureTime { rpcScope.pause(300.milliseconds) } shouldBeGreaterThan 290.milliseconds
    }

    "an RPC made after its scope ended isn't sent, until the scope is reopened" {
      rpcScope.end()
      val calls = AtomicInt(0)

      fun read() =
        retryRpc(rpc, "read") {
          calls.incrementAndFetch()
          CompletableFuture.completedFuture("answer")
        }
      shouldThrow<EtcdRecipeRuntimeException> { read() }.isRpcEnded() shouldBe true
      calls.load() shouldBe 0
      rpcScope.reopen()
      read() shouldBe "answer"
    }

    "an RPC that was cleared to go just before its scope ended is ended too" {
      val ending = RpcScope()
      ending.checkNotEnded()
      ending.end()
      val rpc = CompletableFuture<String>()
      ending.join(rpc)
      rpc.isCancelled shouldBe true
    }

    "an RPC that joins while its scope is ending the others is ended too" {
      val ending = RpcScope()
      val late = CompletableFuture<String>()
      val early =
        object : CompletableFuture<String>() {
          override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            ending.join(late)
            return super.cancel(mayInterruptIfRunning)
          }
        }
      ending.join(early)
      ending.end()
      early.isCancelled shouldBe true
      late.isCancelled shouldBe true
    }

    "a budget keeps its scope when it is bounded or its metrics are replaced" {
      val bounded = rpc.within(null).withMetrics(EtcdMetrics.NoOp)
      endDuring { awaitRpc(bounded, "call", CompletableFuture<String>()) }.isRpcEnded() shouldBe true
    }

    "an interrupt still ends an RPC that has a scope" {
      rpcScope.reopen()
      val outcome = AtomicReference<Result<Unit>?>(null)
      val worker =
        thread(isDaemon = true) {
          outcome.store(runCatching { awaitRpc(rpc, "call", CompletableFuture<Unit>()) })
        }
      Thread.sleep(200)
      worker.interrupt()
      worker.join(TimeUnit.SECONDS.toMillis(10))
      (outcome.load()!!.exceptionOrNull()!!.cause is InterruptedException) shouldBe true
    }

    "a lease revoke isn't ended by the scope that led to it, and doesn't outwait the lease" {
      rpcScope.end()
      val revokes = AtomicInt(0)

      fun clientAnswering(answer: CompletableFuture<LeaseRevokeResponse>): Client {
        val lease =
          mockk<Lease> {
            every { revoke(any()) } answers {
              revokes.incrementAndFetch()
              answer
            }
          }
        return mockk { every { leaseClient } returns lease }
      }

      val answer = CompletableFuture<LeaseRevokeResponse>()
      thread(isDaemon = true) {
        Thread.sleep(500)
        answer.complete(mockk())
      }
      val answered = measureTime { clientAnswering(answer).leaseRevoke(grantedLease(1L), rpc) }
      withClue("the revoke gave up after $answered") { answered shouldBeGreaterThan 450.milliseconds }

      val unanswered = measureTime { clientAnswering(CompletableFuture()).leaseRevoke(grantedLease(2L), rpc) }
      withClue("a revoke of a 2 s lease waited $unanswered") {
        unanswered shouldBeGreaterThan 1_900.milliseconds
        unanswered shouldBeLessThan 5.seconds
      }
      revokes.load() shouldBe 2
    }
  }
}
