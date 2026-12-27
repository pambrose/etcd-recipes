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

package io.etcd.recipes.lock

/**
 * The holds a lock recipe lost (their lease expired, or `close()` released them) that their
 * owners haven't released yet. Each is remembered until its own release, which then returns
 * false, however many holds its owner has taken and released since.
 *
 * It is also the monitor under which a recipe changes its live holds (see [atomically]), so
 * that a release can't run between a hold's removal and the record of its loss and find
 * neither. No RPC runs under it.
 */
internal class LostHolds {
  private class LostHold(
    val owner: Thread,
    // The recipe's own record of the hold, compared by identity
    val hold: Any,
    var releasesDue: Int,
  )

  private val pending = ArrayDeque<LostHold>()

  /** Runs [block] with no other change to this recipe's live or lost holds in between. */
  inline fun <T> atomically(block: () -> T): T = synchronized(this) { block() }

  /** Records that [owner] lost [hold], which it will still release [releasesDue] times. */
  fun record(
    owner: Thread,
    hold: Any,
    releasesDue: Int = 1,
  ) = atomically { pending.addLast(LostHold(owner, hold, releasesDue)) }

  /** Counts a release against [owner]'s latest lost hold; false when it has none. */
  fun consume(owner: Thread): Boolean = atomically { consume(pending.indexOfLast { it.owner === owner }) }

  /** Counts a release against the earliest lost hold, whoever's it was; false when there is none. */
  fun consumeAny(): Boolean = atomically { consume(if (pending.isEmpty()) -1 else 0) }

  /** Drops the record of [hold], if any: it was never handed to its owner. */
  fun forget(hold: Any) {
    atomically { pending.removeAll { it.hold === hold } }
  }

  /**
   * Interrupts the owner of [hold] unless it has released it since: past its release, the
   * thread may be doing something unrelated.
   */
  fun interruptOwnerOf(hold: Any) {
    atomically { pending.firstOrNull { it.hold === hold }?.owner?.interrupt() }
  }

  private fun consume(index: Int): Boolean {
    if (index < 0) return false
    pending[index].releasesDue -= 1
    if (pending[index].releasesDue == 0) pending.removeAt(index)
    return true
  }
}
