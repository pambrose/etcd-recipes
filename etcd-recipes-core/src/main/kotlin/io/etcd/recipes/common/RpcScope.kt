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

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration

/** Ends an RPC, or the pause before its retry, whose [RpcScope] ended: what it was for is over. */
internal class RpcEndedException(
  cause: Throwable? = null,
) : EtcdRecipeRuntimeException("ended: the recipe was closed or has finished", cause)

internal fun Throwable.isRpcEnded(): Boolean = causeChain().any { it is RpcEndedException }

/**
 * The RPCs made for something that can end while they are in progress, such as a recipe that is
 * closed. [end] makes them fail at once, so nothing has to wait for an etcd that isn't answering.
 * An RPC joins by running under a budget made with [RpcResilience.until].
 *
 * Only the wait ends: like one that timed out, an ended write may still commit. Clean up after it
 * with [RpcResilience.forCleanup], whose calls aren't in any scope.
 */
internal class RpcScope {
  private val inProgress: MutableSet<CompletableFuture<*>> = ConcurrentHashMap.newKeySet()
  private val ended = AtomicBoolean(false)

  val hasEnded: Boolean get() = ended.load()

  /** Ends the RPCs in progress, and every later one until [reopen], with [RpcEndedException]. */
  fun end() {
    ended.store(true) // before the sweep: an RPC that joins too late for it sees this
    inProgress.forEach { it.cancel(true) }
  }

  /** For a reusable recipe's next start. */
  fun reopen() = ended.store(false)

  fun checkNotEnded() {
    if (hasEnded) throw RpcEndedException()
  }

  /** Makes [future] one that [end] cancels, until it is given to [leave]. */
  fun join(future: CompletableFuture<*>) {
    inProgress += future
    if (hasEnded) future.cancel(true)
  }

  fun leave(future: CompletableFuture<*>) {
    inProgress -= future
  }

  /** Runs [wait], which waits for [future], until it returns or this ends. */
  fun <T> awaitIn(
    future: CompletableFuture<*>,
    wait: () -> T,
  ): T {
    join(future)
    try {
      return wait()
    } catch (e: CancellationException) {
      throw RpcEndedException(e)
    } finally {
      leave(future)
    }
  }

  /** Sleeps for [delay], or until this ends. */
  fun pause(delay: Duration) {
    val never = CompletableFuture<Unit>()
    awaitIn(never) {
      try {
        never.get(delay.inWholeMilliseconds, TimeUnit.MILLISECONDS)
      } catch (_: TimeoutException) {
        // slept
      }
    }
  }
}
