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

import java.util.concurrent.ConcurrentHashMap

/** One thread's hold on a reentrant lock. */
internal abstract class ThreadHold(
  val owner: Thread,
) {
  /** How many times [owner] has taken the lock and not released it. Changed only by [ThreadHolds]. */
  @Volatile
  var holdCount = 1
}

/** What a release did; see [ThreadHolds.release]. */
internal sealed interface Release<out H> {
  /** It was the last release of [hold], which the caller must now give up in etcd. */
  class Last<H>(
    val hold: H,
  ) : Release<H>

  /** It undid one re-entry; the thread still holds the lock. */
  data object Nested : Release<Nothing>

  /** It was due for a hold that has been lost. */
  data object Lost : Release<Nothing>

  /** The thread had nothing to release. */
  data object NotHeld : Release<Nothing>
}

/**
 * The holds on a thread-owned, reentrant lock: at most one live hold for each thread, plus those
 * lost (their lease expired, or `close()` released them) that their threads haven't released yet.
 *
 * Every change but [publish] runs under one monitor, so that a release can't run between a hold's
 * removal and the record of its loss and find neither. No RPC runs under it.
 */
internal class ThreadHolds<H : ThreadHold> {
  private val live = ConcurrentHashMap<Thread, H>()
  private val lost = LostHolds()

  /** [owner]'s live hold, if any. */
  operator fun get(owner: Thread): H? = live[owner]

  /** Makes [hold] its thread's live hold. */
  fun publish(hold: H) {
    live[hold.owner] = hold
  }

  /** Takes the lock again for a thread that holds it; false when [owner] doesn't. */
  fun reenter(owner: Thread): Boolean =
    lost.atomically {
      val hold = live[owner]
      if (hold != null) hold.holdCount += 1
      hold != null
    }

  /** Counts one release by [owner]: of its live hold, which was taken inside any lost one, or else of a lost one. */
  fun release(owner: Thread): Release<H> =
    lost.atomically {
      val hold = live[owner]
      when {
        hold == null -> {
          if (lost.consume(owner)) Release.Lost else Release.NotHeld
        }

        hold.holdCount > 1 -> {
          hold.holdCount -= 1
          Release.Nested
        }

        else -> {
          live.remove(owner)
          Release.Last(hold)
        }
      }
    }

  /** Moves [hold] from live to lost. False when it was no longer live, so somebody else ended it. */
  fun lose(hold: H): Boolean =
    lost.atomically {
      live.remove(hold.owner, hold).also { wasLive ->
        if (wasLive) lost.record(hold.owner, hold, hold.holdCount)
      }
    }

  /** Loses every live hold, passing each to [onLost] outside the monitor. */
  fun loseAll(onLost: (H) -> Unit) = live.values.toList().forEach { hold -> if (lose(hold)) onLost(hold) }

  /** Takes back [hold], which was published but never handed to its thread, along with its loss if [lose] ran first. */
  fun withdraw(hold: H) {
    lost.atomically { if (!live.remove(hold.owner, hold)) lost.forget(hold) }
  }

  /** Interrupts the thread that lost [hold], unless it has released it since. */
  fun interruptOwnerOf(hold: H) = lost.interruptOwnerOf(hold)
}
