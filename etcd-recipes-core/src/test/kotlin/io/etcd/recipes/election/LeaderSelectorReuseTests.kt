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

package io.etcd.recipes.election

import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.inBackground
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Regression test for: LeaderSelector with the default internal executor
// could not be re-used after close() because close() shut down the
// ExecutorService and a subsequent start() would dispatch onto a terminated pool.
class LeaderSelectorReuseTests : StringSpec() {
  init {
    "startWorksAfterCloseWithInternalExecutor" {
      val path = "/election/LeaderSelectorReuseTests"
      val tookLeadership = AtomicInt(0)

      connectToEtcd(urls) { client ->
        // No userExecutor — the LeaderSelector creates its own ExecutorService.
        val selector =
          LeaderSelector(
            client,
            path,
            takeLeadershipBlock = { tookLeadership.incrementAndFetch() },
          )

        // First cycle.
        selector.start()
        selector.waitOnLeadershipComplete()
        selector.close()

        // Bug: this second start() previously threw RejectedExecutionException
        // because close() had shut down the internal executor.
        selector.start()
        selector.waitOnLeadershipComplete()
        selector.close()

        tookLeadership.load() shouldBe 2
        selector.hasExceptions shouldBe false
      }
    }

    // Symmetric to the internal-executor case: a user-supplied executor must
    // survive close() so the same instance can be re-used, and close() must
    // NOT shut down the user's executor (it didn't create it).
    "startWorksAfterCloseWithUserExecutor" {
      val path = "/election/LeaderSelectorReuseTests-userExecutor"
      val tookLeadership = AtomicInt(0)
      val userExecutor = Executors.newFixedThreadPool(3)

      try {
        connectToEtcd(urls) { client ->
          val selector =
            LeaderSelector(
              client,
              path,
              takeLeadershipBlock = { tookLeadership.incrementAndFetch() },
              executorService = userExecutor,
            )

          selector.start()
          selector.waitOnLeadershipComplete()
          selector.close()

          // The user's executor must remain usable across close().
          userExecutor.isShutdown shouldBe false

          selector.start()
          selector.waitOnLeadershipComplete()
          selector.close()

          tookLeadership.load() shouldBe 2
          selector.hasExceptions shouldBe false
          userExecutor.isShutdown shouldBe false
        }
      } finally {
        userExecutor.shutdown()
        userExecutor.awaitTermination(5, TimeUnit.SECONDS)
      }
    }

    "close() returns when it comes as a finished selector starts again" {
      val path = "/election/LeaderSelectorReuseTests-close-in-restart"
      connectToEtcd(urls) { client ->
        client.deleteChildren(path)
        repeat(150) { round ->
          val terms = AtomicInt(0)
          val selector =
            LeaderSelector(
              client,
              path,
              // The first term ends at once, and the second lasts until the selector is closed
              takeLeadershipBlock = { if (terms.incrementAndFetch() > 1) it.waitUntilFinished() },
            )
          selector.start()
          selector.waitOnLeadershipComplete()

          val together = CyclicBarrier(2)
          val restarted =
            inBackground {
              together.await()
              selector.start()
            }
          val closed =
            inBackground {
              together.await()
              selector.close()
            }
          withClue("round $round: close() went on waiting for the term it should have ended") {
            pollUntil(15.seconds, 1.milliseconds) { closed.isDone && restarted.isDone } shouldBe true
          }
          closed.get().getOrThrow()
          selector.close() // the restart may have come second
        }
        client.deleteChildren(path)
      }
    }

    "listeners still hear about failures after a close and restart" {
      connectToEtcd(urls) { client ->
        val reported = AtomicInt(0)
        val selector =
          LeaderSelector(
            client,
            "/election/LeaderSelectorReuseTests-listeners",
            takeLeadershipBlock = { error("term failed") },
          )
        selector.addBackgroundExceptionListener { _, _ -> reported.incrementAndFetch() }
        for (cycle in 1..3) {
          selector.start()
          selector.waitOnLeadershipComplete()
          selector.close()
          withClue("cycle $cycle's failure never reached the listener") {
            pollUntil(5.seconds) { reported.load() == cycle } shouldBe true
          }
        }
      }
    }
  }
}
