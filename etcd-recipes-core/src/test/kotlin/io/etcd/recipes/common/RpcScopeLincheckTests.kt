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

import io.kotest.core.spec.style.StringSpec
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue

/** Callers sending RPCs in an [RpcScope] while `close()` ends it, for Lincheck. */
class RpcScopeOperations {
  private val scope = RpcScope()
  private val sent = ConcurrentLinkedQueue<CompletableFuture<Unit>>()

  @Operation
  fun send() {
    try {
      scope.checkNotEnded()
      val rpc = CompletableFuture<Unit>()
      scope.join(rpc)
      sent += rpc
    } catch (_: RpcEndedException) {
      // Refused: the scope had ended
    }
  }

  @Operation
  fun end() = scope.end()

  @Validate
  fun noneOutlivesTheScope() = check(!scope.hasEnded || sent.all { it.isCancelled }) { "an RPC outlived its scope" }
}

/**
 * RPCs are sent on their callers' threads while `close()` ends their scope on another. Lincheck
 * tries the orders in which their steps can interleave, for one that leaves an RPC running: its
 * caller would then sit out the outage that `close()` is there to end.
 */
class RpcScopeLincheckTests : StringSpec() {
  init {
    "an RPC sent as its scope ends is ended too" {
      // Fixed scenarios: in a random one, a later end() usually sweeps up what an earlier one missed
      ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(1_000)
        .addCustomScenario {
          parallel {
            thread {
              actor(RpcScopeOperations::send)
              actor(RpcScopeOperations::send)
            }
            thread { actor(RpcScopeOperations::end) }
          }
        }.addCustomScenario {
          parallel {
            thread { actor(RpcScopeOperations::send) }
            thread { actor(RpcScopeOperations::send) }
            thread { actor(RpcScopeOperations::end) }
          }
        }.check(RpcScopeOperations::class)
    }
  }
}
