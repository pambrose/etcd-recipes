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

import io.etcd.jetcd.Client
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.awaitOrFail
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.getOption
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.etcd.recipes.coroutines.awaitAcquire
import io.etcd.recipes.coroutines.awaitRelease
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * What a thread or coroutine sees after its hold was lost (its lease expired):
 *
 * - a coroutine's release of a lost permit never gives up another coroutine's live one;
 * - a lost hold is remembered through a nested re-acquisition, so each `unlock()` of it
 *   returns false rather than throwing;
 * - the opt-in interrupt reaches only a thread that is still inside the hold it lost.
 */
class LostHoldTests : StringSpec() {
  private val base = "/locks/${javaClass.simpleName}"

  private fun entries(
    client: Client,
    prefix: String,
  ) = client.getResponse("$prefix/", getOption { isPrefix(true) }).kvs.filter { it.lease > 0L }

  // Expires the only (or oldest) hold under [prefix], as a partition longer than its TTL would.
  private fun loseOldestHold(
    client: Client,
    prefix: String,
  ) {
    client.leaseClient.revoke(entries(client, prefix).minBy { it.createRevision }.lease).get()
  }

  // Acquires a hold on a thread of its own, loses it, calls [release] while a lock-lost listener is
  // still running, then lets the listener finish. Whether the thread was interrupted after that.
  private fun interruptedAfterRelease(
    loseHold: () -> Unit,
    addListener: (() -> Unit) -> Unit,
    acquire: () -> Unit,
    release: () -> Boolean,
  ): Boolean {
    val listenerRunning = CountDownLatch(1)
    val finishListener = CountDownLatch(1)
    addListener {
      listenerRunning.countDown()
      finishListener.await()
    }
    var outcome: Result<Boolean>? = null
    thread {
      outcome =
        runCatching {
          acquire()
          loseHold()
          listenerRunning.awaitOrFail(20.seconds, "the lock-lost listener")
          release() shouldBe false
          // The thread has moved on to unrelated work
          finishListener.countDown()
          runCatching { Thread.sleep(250) }.exceptionOrNull() is InterruptedException
        }
    }.join(30_000)
    return checkNotNull(outcome) { "the holder thread never finished" }.getOrThrow()
  }

  init {
    "a coroutine whose permit was lost never gives up another coroutine's live permit" {
      connectToEtcd(urls) { client ->
        val path = "$base/suspend-release"
        client.deleteChildren(path)
        DistributedSemaphore(client, path, 2).use { semaphore ->
          runBlocking {
            semaphore.awaitAcquire() // A
            val aEntry = entries(client, "$path/holders").single().key.asString
            semaphore.awaitAcquire() // B
            loseOldestHold(client, "$path/holders") // A's
            pollUntil(20.seconds) { semaphore.hasExceptions } shouldBe true
            withClue("A's release said it gave up a live permit") { semaphore.awaitRelease() shouldBe false }
            withClue("A's release gave up B's live permit") {
              val live = entries(client, "$path/holders")
              live shouldHaveSize 1
              (live.single().key.asString == aEntry) shouldBe false
            }
            semaphore.awaitRelease() shouldBe true // B's
            entries(client, "$path/holders") shouldHaveSize 0
          }
        }
        client.deleteChildren(path)
      }
    }

    "a hold lost before a nested re-acquisition is still reported by its own unlock" {
      connectToEtcd(urls) { client ->
        val path = "$base/nested"
        client.deleteChildren(path)
        DistributedMutex(client, "$path/mutex").use { mutex ->
          DistributedReadWriteLock(client, "$path/rw").use { rwLock ->
            val locks =
              listOf(
                Triple("mutex", mutex as EtcdLock, "$path/mutex"),
                Triple("write lock", rwLock.writeLock, "$path/rw"),
                Triple("read lock", rwLock.readLock, "$path/rw"),
              )
            for ((name, lock, lockPath) in locks) {
              withClue(name) {
                lock.lock()
                loseOldestHold(client, lockPath)
                pollUntil(20.seconds) { !lock.isHeldByCurrentThread } shouldBe true
                lock.lock() // a helper inside the outer withLock takes the same lock
                lock.unlock() shouldBe true
                lock.unlock() shouldBe false // the outer hold, lost
                shouldThrow<IllegalMonitorStateException> { lock.unlock() }
              }
            }
          }
        }
        client.deleteChildren(path)
      }
    }

    "two holds lost in turn by one thread are each reported" {
      connectToEtcd(urls) { client ->
        val path = "$base/lost-twice"
        client.deleteChildren(path)
        DistributedMutex(client, path).use { mutex ->
          repeat(2) {
            mutex.lock()
            loseOldestHold(client, path)
            pollUntil(20.seconds) { !mutex.isHeldByCurrentThread } shouldBe true
          }
          mutex.unlock() shouldBe false
          mutex.unlock() shouldBe false
          shouldThrow<IllegalMonitorStateException> { mutex.unlock() }
        }
        client.deleteChildren(path)
      }
    }

    "interruptOnLockLoss doesn't interrupt a thread that already unlocked" {
      connectToEtcd(urls) { client ->
        val path = "$base/late-interrupt"
        client.deleteChildren(path)
        DistributedMutex(client, "$path/mutex", interruptOnLockLoss = true).use { mutex ->
          withClue("mutex") {
            interruptedAfterRelease(
              loseHold = { loseOldestHold(client, "$path/mutex") },
              addListener = { onLost -> mutex.addLockLostListener { onLost() } },
              acquire = { mutex.lock() },
              release = { mutex.unlock() },
            ) shouldBe false
          }
        }
        DistributedReadWriteLock(client, "$path/rw", interruptOnLockLoss = true).use { rwLock ->
          withClue("write lock") {
            interruptedAfterRelease(
              loseHold = { loseOldestHold(client, "$path/rw") },
              addListener = { onLost -> rwLock.writeLock.addLockLostListener { onLost() } },
              acquire = { rwLock.writeLock.lock() },
              release = { rwLock.writeLock.unlock() },
            ) shouldBe false
          }
        }
        DistributedSemaphore(client, "$path/semaphore", 1, interruptOnPermitLoss = true).use { semaphore ->
          withClue("semaphore") {
            interruptedAfterRelease(
              loseHold = { loseOldestHold(client, "$path/semaphore/holders") },
              addListener = { onLost -> semaphore.addPermitLostListener { onLost() } },
              acquire = { semaphore.acquire() },
              release = { semaphore.release() },
            ) shouldBe false
          }
        }
        client.deleteChildren(path)
      }
    }
  }
}
