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

package io.etcd.recipes.queue

import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.HookedClient
import io.etcd.recipes.common.IntCodec
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.deleteChildren
import io.etcd.recipes.common.finishesWithin
import io.etcd.recipes.common.getChildrenKeys
import io.etcd.recipes.common.putValue
import io.etcd.recipes.common.urls
import io.etcd.recipes.coroutines.awaitTryDequeue
import io.etcd.recipes.coroutines.receive
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * No queue operation loses or misplaces an item:
 *
 * - an item a typed queue can't decode is handed to the caller, raw, in the exception;
 * - an item put back after a cancelled take survives a producer that reused its key;
 * - keys don't depend on the JVM's default locale, which would sort them after other
 *   producers' keys;
 * - a batch over etcd's limit on operations per transaction fails with an error that says so;
 * - a bounded take returns by its deadline when etcd is unreachable, but still takes an item
 *   that is there however short the timeout.
 */
class QueueItemSafetyTests : StringSpec() {
  private val base = "/queue/${javaClass.simpleName}"

  private fun AbstractQueue.drain(): List<String> = generateSequence { tryDequeue()?.asString }.toList()

  init {
    "a typed take that can't decode its item throws the item's raw value" {
      connectToEtcd(urls).use { client ->
        val path = "$base/undecodable"
        client.deleteChildren(path)

        suspend fun check(
          name: String,
          enqueue: (String) -> Unit,
          take: suspend () -> Int?,
        ) {
          withClue(name) {
            enqueue("not-a-number")
            enqueue("7")
            val failure = shouldThrow<UndecodableItemException> { take() }
            failure.value.asString shouldBe "not-a-number"
            failure.key shouldContain path
            (failure.cause is NumberFormatException) shouldBe true
            take() shouldBe 7 // the items behind it aren't blocked
          }
        }

        TypedDistributedQueue(client, "$path/fifo", IntCodec).use { queue ->
          val enqueue: (String) -> Unit = { queue.untyped.enqueue(it) }
          check("dequeue", enqueue) { queue.dequeue() }
          check("tryDequeue", enqueue) { queue.tryDequeue() }
          check("poll", enqueue) { queue.poll(5.seconds) }
          check("receive", enqueue) { queue.receive() }
          check("receive(timeout)", enqueue) { queue.receive(5.seconds) }
          check("awaitTryDequeue", enqueue) { queue.awaitTryDequeue() }
        }
        TypedDistributedPriorityQueue(client, "$path/priority", IntCodec).use { queue ->
          val enqueue: (String) -> Unit = { queue.untyped.enqueue(it, 1) }
          check("priority dequeue", enqueue) { queue.dequeue() }
          check("priority tryDequeue", enqueue) { queue.tryDequeue() }
          check("priority poll", enqueue) { queue.poll(5.seconds) }
          check("priority receive", enqueue) { queue.receive() }
          check("priority receive(timeout)", enqueue) { queue.receive(5.seconds) }
          check("priority awaitTryDequeue", enqueue) { queue.awaitTryDequeue() }
        }
        client.deleteChildren(path)
      }
    }

    "an item put back after its key was reused is kept, not dropped" {
      connectToEtcd(urls) { client ->
        val path = "$base/reused-key"
        client.deleteChildren(path)
        DistributedPriorityQueue(client, path, minimumWaitTime = 0.milliseconds).use { queue ->
          queue.enqueue("cancelled", 1)
          val taken = queue.takeEntry(null).shouldNotBeNull() // the bucket is now empty
          queue.enqueue("new", 1) // restarts the bucket's sequence, so it reuses the taken key
          queue.restoreTaken(taken)
          queue.drain() shouldContainExactlyInAnyOrder ["cancelled", "new"]
        }
        DistributedQueue(client, "$path/fifo").use { queue ->
          queue.enqueue("cancelled")
          val taken = queue.takeEntry(null).shouldNotBeNull()
          client.putValue(taken.key.asString, "new")
          queue.restoreTaken(taken)
          queue.drain() shouldBe ["new", "cancelled"]
        }
        client.deleteChildren(path)
      }
    }

    "an item can be put back after its queue was closed" {
      connectToEtcd(urls) { client ->
        val path = "$base/closed"
        client.deleteChildren(path)
        val priority = DistributedPriorityQueue(client, "$path/priority", minimumWaitTime = 0.milliseconds)
        priority.enqueue("cancelled", 1)
        val taken = priority.takeEntry(null).shouldNotBeNull()
        priority.enqueue("new", 1) // reuses the taken key, so putting the item back takes a new one
        priority.close()
        priority.restoreTaken(taken)
        priority.exceptions.shouldBeEmpty()
        DistributedPriorityQueue(client, "$path/priority", minimumWaitTime = 0.milliseconds).use { queue ->
          queue.drain() shouldBe ["new", "cancelled"]
        }

        val fifo = DistributedQueue(client, "$path/fifo")
        fifo.enqueue("cancelled")
        val takenFirst = fifo.takeEntry(null).shouldNotBeNull()
        fifo.close()
        fifo.restoreTaken(takenFirst)
        DistributedQueue(client, "$path/fifo").use { queue -> queue.drain() shouldBe ["cancelled"] }
        client.deleteChildren(path)
      }
    }

    "an enqueue never overwrites an item put back under the key it chose" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/overwrite"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        DistributedPriorityQueue(client, path, minimumWaitTime = 0.milliseconds).use { producer ->
          DistributedPriorityQueue(etcd, path, minimumWaitTime = 0.milliseconds).use { consumer ->
            consumer.enqueue("cancelled", 1)
            val taken = consumer.takeEntry(null).shouldNotBeNull()
            // The producer has read an empty bucket; the item comes back before it writes
            client.beforeTxn.store { consumer.restoreTaken(taken) }
            producer.enqueue("new", 1)
            consumer.drain() shouldBe ["cancelled", "new"]
          }
        }
        etcd.deleteChildren(path)
      }
    }

    "queue keys use ASCII digits whatever the default locale" {
      connectToEtcd(urls) { client ->
        val path = "$base/locale"
        client.deleteChildren(path)
        val original = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("fa-IR")) // formats digits as U+06F0..U+06F9
        try {
          DistributedPriorityQueue(client, "$path/priority", minimumWaitTime = 0.milliseconds).use {
            it.enqueue("a", 3)
          }
          DistributedQueue(client, "$path/fifo").use {
            it.enqueue("a")
            it.enqueueAll(["b".asByteSequence])
          }
          DistributedWorkQueue(client, "$path/work").use {
            it.enqueue("a")
            it.enqueueAll(["b".asByteSequence])
            it.enqueue("c", 10.minutes)
          }
        } finally {
          Locale.setDefault(original)
        }
        val keys = client.getChildrenKeys(path)
        keys shouldHaveSize 6
        keys.filter { key -> key.any { it.code > 127 } }.shouldBeEmpty()
        client.deleteChildren(path)
      }
    }

    "a batch over etcd's transaction limit fails with an error that says why" {
      connectToEtcd(urls) { client ->
        val path = "$base/big-batch"
        client.deleteChildren(path)
        val batch: List<ByteSequence> = List(200) { "v$it".asByteSequence }
        val failures =
          [
            DistributedQueue(client, "$path/fifo").use { queue ->
              shouldThrow<EtcdRecipeRuntimeException> { queue.enqueueAll(batch) }
            },
            DistributedWorkQueue(client, "$path/work").use { queue ->
              shouldThrow<EtcdRecipeRuntimeException> { queue.enqueueAll(batch) }
            },
          ]
        for (failure in failures) {
          failure.message.shouldNotBeNull() shouldContain "200"
          failure.message.shouldNotBeNull() shouldContain "max-txn-ops"
        }
        withClue("part of a rejected batch was enqueued") { client.getChildrenKeys(path).shouldBeEmpty() }
      }
    }

    "a bounded take returns by its deadline when etcd is unreachable" {
      connectToEtcd(urls) { etcd ->
        val client = HookedClient(etcd)
        client.hangKv.store(true)
        DistributedQueue(client, "$base/unreachable-fifo").use { queue ->
          var polled: Result<ByteSequence?>? = null
          withClue("poll(300 ms) outlived its deadline") {
            finishesWithin(8) { polled = runCatching { queue.poll(300.milliseconds) } } shouldBe true
          }
          withClue("poll threw ${polled!!.exceptionOrNull()}") { polled.isSuccess shouldBe true }
          polled.getOrNull() shouldBe null
        }
        DistributedWorkQueue(client, "$base/unreachable-work").use { queue ->
          var received: Result<DistributedWorkQueue.WorkItem?>? = null
          withClue("receive(300 ms) outlived its deadline") {
            finishesWithin(8) { received = runCatching { queue.receive(300.milliseconds) } } shouldBe true
          }
          withClue("receive threw ${received!!.exceptionOrNull()}") { received.isSuccess shouldBe true }
          received.getOrNull() shouldBe null
        }
      }
    }

    "a bounded receive returns by its deadline when etcd doesn't answer its housekeeping" {
      val leftovers =
        mapOf<String, (Client, String) -> Unit>(
          "moving a delayed item to the queue" to { etcd, path -> etcd.putValue("$path/delayed/0-job", "job") },
          "reclaiming an orphan" to { etcd, path -> etcd.putValue("$path/claimed/job", "job") },
          "dead-lettering an item" to { etcd, path ->
            etcd.putValue("$path/items/job", "job")
            etcd.putValue("$path/attempts/job", WorkQueueConfig().maxDeliveries)
          },
        )
      connectToEtcd(urls) { etcd ->
        for ((name, leave) in leftovers) {
          val path = "$base/housekeeping"
          etcd.deleteChildren(path)
          leave(etcd, path)
          val client = HookedClient(etcd)
          client.beforeTxn.store { client.hangKv.store(true) }
          DistributedWorkQueue(client, path).use { queue ->
            var received: Result<DistributedWorkQueue.WorkItem?>? = null
            withClue("receive(300 ms) outlived its deadline while $name") {
              finishesWithin(8) { received = runCatching { queue.receive(300.milliseconds) } } shouldBe true
            }
            withClue("receive threw ${received!!.exceptionOrNull()}") { received.isSuccess shouldBe true }
            received.getOrNull() shouldBe null
          }
          etcd.deleteChildren(path)
        }
      }
    }

    "a poll whose first read was slow still returns close to its timeout" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/slow-then-gone"
        etcd.deleteChildren(path)
        DistributedQueue(etcd, path).use { it.enqueue("a") }

        fun pollTime(prepare: (HookedClient) -> Unit): Duration {
          val client = HookedClient(etcd)
          prepare(client)
          return DistributedQueue(client, path).use { queue ->
            measureTime { runCatching { queue.poll(3.seconds) }.getOrThrow() shouldBe null }
          }
        }

        // The first read fails late, and its retry is never answered
        val retried =
          pollTime { client ->
            client.beforeGet.store {
              Thread.sleep(2_000)
              client.hangKv.store(true)
              throw StatusRuntimeException(Status.UNAVAILABLE.withDescription("no leader"))
            }
          }
        withClue("a retried read ran past the 3 s timeout") { retried shouldBeLessThan 4.5.seconds }

        // The first of the two reads that find the head answers late, and the second never does
        val second =
          pollTime { client ->
            client.afterGet.store {
              Thread.sleep(2_000)
              client.hangKv.store(true)
            }
          }
        withClue("the second read ran past the 3 s timeout") { second shouldBeLessThan 4.5.seconds }
        etcd.deleteChildren(path)
      }
    }

    "a very short timeout still takes an item that is there" {
      connectToEtcd(urls) { etcd ->
        val path = "$base/short-timeout"
        etcd.deleteChildren(path)
        val client = HookedClient(etcd)
        DistributedQueue(client, "$path/fifo").use { queue ->
          queue.enqueue("a")
          client.beforeTxn.store { Thread.sleep(200) } // the take commits well past the deadline
          queue.poll(1.milliseconds).shouldNotBeNull().asString shouldBe "a"
        }
        DistributedWorkQueue(client, "$path/work").use { queue ->
          queue.enqueue("a")
          queue.receive(1.milliseconds).shouldNotBeNull().ack() shouldBe true
        }
        etcd.deleteChildren(path)
      }
    }
  }
}
