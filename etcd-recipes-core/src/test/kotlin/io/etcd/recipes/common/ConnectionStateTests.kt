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

import io.etcd.jetcd.Client
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for the connection-state machinery on [EtcdConnector]: recipes feed
 * their watch-recovery and lease events into the protected report hooks, and the
 * connector derives CONNECTED/SUSPENDED/RECONNECTED/LOST transitions for listeners.
 * No etcd needed — the client is never touched.
 */
class ConnectionStateTests : StringSpec() {
  private class TestConnector : EtcdConnector(mockk<Client>()) {
    fun watchEvent(event: WatchRecoveryEvent) = reportRecoveryEvent(event)

    fun leaseEvent(event: LeaseEvent) = reportLeaseEvent(event)

    fun mirror(inner: EtcdConnector) = forwardHealthOf(inner)
  }

  private val boom = RuntimeException("stream error")

  init {
    "initial state is CONNECTED" {
      TestConnector().connectionState shouldBe ConnectionState.CONNECTED
    }

    "watch suspension and recovery drive SUSPENDED then RECONNECTED" {
      val connector = TestConnector()
      val transitions = CopyOnWriteArrayList<Pair<ConnectionState, ConnectionState>>()
      connector.addConnectionStateListener { new, prev -> transitions += new to prev }

      connector.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))
      connector.connectionState shouldBe ConnectionState.SUSPENDED

      connector.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 42))
      connector.connectionState shouldBe ConnectionState.RECONNECTED

      // Listeners run on the connector's notifier: wait for both deliveries
      pollUntil(5.seconds) { transitions.size == 2 } shouldBe true
      transitions shouldBe [
        ConnectionState.SUSPENDED to ConnectionState.CONNECTED,
        ConnectionState.RECONNECTED to ConnectionState.SUSPENDED,
      ]
    }

    "lease expiry drives LOST and restoration drives RECONNECTED" {
      val connector = TestConnector()
      connector.leaseEvent(LeaseEvent.Expired(7L, null))
      connector.connectionState shouldBe ConnectionState.LOST

      connector.leaseEvent(LeaseEvent.Restored(7L, 8L))
      connector.connectionState shouldBe ConnectionState.RECONNECTED
    }

    "abandoned recovery drives LOST" {
      val connector = TestConnector()
      connector.watchEvent(WatchRecoveryEvent.Failed("/k", boom))
      connector.connectionState shouldBe ConnectionState.LOST
    }

    "a permanent LOST ends when the recipe replaced the stream behind it" {
      val connector = TestConnector()
      connector.leaseEvent(LeaseEvent.Failed(7L, null))
      connector.leaseEvent(LeaseEvent.Restored(1L, 1L)) // another lease's
      connector.connectionState shouldBe ConnectionState.LOST

      connector.reportStreamRetired(remaining = ConnectionState.SUSPENDED)
      connector.connectionState shouldBe ConnectionState.SUSPENDED
      connector.leaseEvent(LeaseEvent.Restored(1L, 1L)) // which was the suspended one
      connector.connectionState shouldBe ConnectionState.RECONNECTED
    }

    "replacing a stream of a connector that had no trouble changes nothing" {
      val connector = TestConnector()
      connector.reportStreamRetired(remaining = ConnectionState.RECONNECTED)
      connector.connectionState shouldBe ConnectionState.CONNECTED
    }

    "what a recipe reported lost keeps it LOST until it is regained" {
      val connector = TestConnector()
      val writes = Any()
      connector.reportLost(writes)
      connector.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))
      connector.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1L))
      connector.connectionState shouldBe ConnectionState.LOST
      connector.reportRegained(Any()) // something else
      connector.connectionState shouldBe ConnectionState.LOST
      connector.reportRegained(writes)
      connector.connectionState shouldBe ConnectionState.RECONNECTED
    }

    "regaining what was never lost changes nothing" {
      val connector = TestConnector()
      connector.reportRegained(Any())
      connector.connectionState shouldBe ConnectionState.CONNECTED
    }

    "a stream that is gone for good outlasts a loss that was regained" {
      val connector = TestConnector()
      val writes = Any()
      connector.reportLost(writes)
      connector.watchEvent(WatchRecoveryEvent.Failed("/k", boom))
      connector.reportRegained(writes)
      connector.connectionState shouldBe ConnectionState.LOST
    }

    "a mirrored permanent LOST lasts until its connector reports that it is over" {
      val inner = TestConnector()
      val other = TestConnector()
      val outer = TestConnector()
      outer.mirror(inner)
      outer.mirror(other)

      inner.leaseEvent(LeaseEvent.Failed(7L, null))
      pollUntil(5.seconds) { outer.isLostForGood } shouldBe true
      other.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))
      other.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1))
      outer.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1))
      Thread.sleep(300) // other's events arrive on its notifier
      outer.connectionState shouldBe ConnectionState.LOST

      inner.reportStreamRetired(remaining = ConnectionState.RECONNECTED)
      pollUntil(5.seconds) { outer.connectionState == ConnectionState.RECONNECTED } shouldBe true
    }

    "a mirrored permanent LOST ends with the mirroring" {
      val inner = TestConnector()
      val outer = TestConnector()
      val stopMirroring = outer.mirror(inner)
      inner.leaseEvent(LeaseEvent.Failed(7L, null))
      pollUntil(5.seconds) { outer.isLostForGood } shouldBe true

      stopMirroring()
      outer.reportConnectionSuspended()
      outer.connectionState shouldBe ConnectionState.SUSPENDED
    }

    "a loss that was still to be delivered when the mirroring ended is ignored" {
      val inner = TestConnector()
      val outer = TestConnector()
      val delivering = CountDownLatch(1)
      val goOn = CountDownLatch(1)
      val delivered = CountDownLatch(1)
      // Listeners are notified in the order they were added, so this one holds up the mirror's
      inner.addConnectionStateListener { _, _ ->
        delivering.countDown()
        goOn.await()
      }
      val stopMirroring = outer.mirror(inner)
      inner.addConnectionStateListener { _, _ -> delivered.countDown() }
      inner.leaseEvent(LeaseEvent.Failed(7L, null))
      delivering.await(5, TimeUnit.SECONDS) shouldBe true

      stopMirroring()
      goOn.countDown()
      delivered.await(5, TimeUnit.SECONDS) shouldBe true
      outer.connectionState shouldBe ConnectionState.CONNECTED
      outer.isLostForGood shouldBe false
    }

    "a connector's own permanent LOST outlasts the mirroring" {
      val inner = TestConnector()
      val outer = TestConnector()
      val stopMirroring = outer.mirror(inner)
      outer.watchEvent(WatchRecoveryEvent.Failed("/k", boom))
      stopMirroring()
      outer.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1))
      outer.connectionState shouldBe ConnectionState.LOST
    }

    "a connector's own permanent LOST outlasts the recovery of one it mirrors" {
      val inner = TestConnector()
      val outer = TestConnector()
      outer.mirror(inner)
      outer.watchEvent(WatchRecoveryEvent.Failed("/k", boom))
      inner.leaseEvent(LeaseEvent.Expired(7L, null))
      inner.leaseEvent(LeaseEvent.Restored(7L, 8L))
      Thread.sleep(300) // inner's events arrive on its notifier
      outer.connectionState shouldBe ConnectionState.LOST
    }

    "repeated events do not re-notify" {
      val connector = TestConnector()
      val transitions = CopyOnWriteArrayList<ConnectionState>()
      connector.addConnectionStateListener { new, _ -> transitions += new }

      connector.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))
      connector.leaseEvent(LeaseEvent.Suspended(7L, boom))
      connector.watchEvent(WatchRecoveryEvent.Suspended("/k2", boom))
      // Delivery is asynchronous but ordered: once this sentinel arrives, all earlier ones have
      connector.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1))

      pollUntil(5.seconds) { ConnectionState.RECONNECTED in transitions } shouldBe true
      transitions shouldBe [ConnectionState.SUSPENDED, ConnectionState.RECONNECTED]
    }

    "listener exceptions are recorded and do not block other listeners" {
      val connector = TestConnector()
      val seen = CopyOnWriteArrayList<ConnectionState>()
      connector.addConnectionStateListener { _, _ -> throw IllegalStateException("listener bug") }
      connector.addConnectionStateListener { new, _ -> seen += new }

      connector.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))

      pollUntil(5.seconds) { seen.isNotEmpty() } shouldBe true
      seen shouldBe [ConnectionState.SUSPENDED]
      connector.hasExceptions shouldBe true
      connector.exceptions.first().shouldBeInstanceOf<IllegalStateException>()
    }

    "removed listeners stop receiving transitions" {
      val connector = TestConnector()
      val seen = CopyOnWriteArrayList<ConnectionState>()
      val sentinel = CopyOnWriteArrayList<ConnectionState>()
      val listener = ConnectionStateListener { new, _ -> seen += new }
      connector.addConnectionStateListener(listener)
      connector.addConnectionStateListener { new, _ -> sentinel += new }
      connector.watchEvent(WatchRecoveryEvent.Suspended("/k", boom))
      connector.removeConnectionStateListener(listener)
      connector.watchEvent(WatchRecoveryEvent.Resubscribed("/k", 1))

      // Delivery is ordered: once the sentinel has the second change, the first was delivered
      pollUntil(5.seconds) { ConnectionState.RECONNECTED in sentinel } shouldBe true
      seen shouldBe [ConnectionState.SUSPENDED]
    }
  }
}
