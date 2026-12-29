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

package io.etcd.recipes.lock

import io.kotest.core.spec.style.StringSpec
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param

// Never started: only an identity. Its own hash code, since Lincheck replaces the default one
// while operations run, and the holds are published before that.
@Suppress("EqualsWithHashCodeExist") // still equal only to itself
private class Owner(
  val index: Int,
) : Thread() {
  override fun hashCode() = index
}

private class TestHold(
  owner: Thread,
) : ThreadHold(owner)

/** The operations on [ThreadHolds] that a lock's threads and its lease callbacks run at once, for Lincheck. */
@Param(name = "owner", gen = IntGen::class, conf = "0:1")
class ThreadHoldsOperations {
  // Not static: Lincheck snapshots whatever static fields reach, and can't do that for a Thread
  private val owners = List(2) { Owner(it) }
  private val granted = owners.map { TestHold(it) }
  private val holds = ThreadHolds<TestHold>().also { granted.forEach(it::publish) }

  @Operation
  fun reenter(
    @Param(name = "owner") owner: Int,
  ) = holds.reenter(owners[owner])

  @Operation
  fun release(
    @Param(name = "owner") owner: Int,
  ) = holds.release(owners[owner])::class.simpleName

  @Operation
  fun lose(
    @Param(name = "owner") owner: Int,
  ) = holds.lose(granted[owner])

  @Operation
  fun withdraw(
    @Param(name = "owner") owner: Int,
  ) = holds.withdraw(granted[owner])

  @Operation
  fun isHeld(
    @Param(name = "owner") owner: Int,
  ) = holds[owners[owner]] != null
}

/** The only thread that holds a lock releasing it while `close()` takes every hold away, for Lincheck. */
class LoneHoldOperations {
  private val owner = Owner(0)
  private val holds = ThreadHolds<TestHold>().also { it.publish(TestHold(owner)) }

  @Operation
  fun reenter() = holds.reenter(owner)

  @Operation
  fun release() = holds.release(owner)::class.simpleName

  @Operation
  fun loseAll() = holds.loseAll().size
}

/**
 * A lock's holds are released by their threads while its lease callbacks and `close()` take them
 * away. Lincheck checks that these behave as if they ran one at a time, so a release never finds a
 * hold neither live nor lost.
 */
class ThreadHoldsLincheckTests : StringSpec() {
  // Short scenarios: a race here needs only two or three operations
  private fun modelChecking() =
    ModelCheckingOptions()
      .iterations(30)
      .invocationsPerIteration(200)
      .actorsBefore(1)
      .actorsPerThread(2)
      .actorsAfter(2)

  init {
    "concurrent releases, re-entries, and losses of holds are linearizable" {
      modelChecking().check(ThreadHoldsOperations::class)
    }

    // Otherwise close() could throw, and leave the holds it hadn't reached yet
    "the last hold's release while close() takes the holds away is linearizable" {
      modelChecking().check(LoneHoldOperations::class)
    }
  }
}
