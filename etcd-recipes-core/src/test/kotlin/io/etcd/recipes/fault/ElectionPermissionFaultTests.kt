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

package io.etcd.recipes.fault

import com.pambrose.common.util.randomId
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.auth.Permission
import io.etcd.jetcd.options.OptionsUtil
import io.etcd.recipes.common.ConnectionState
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RetryPolicy
import io.etcd.recipes.common.WatchResilience
import io.etcd.recipes.common.asByteSequence
import io.etcd.recipes.common.connectToEtcd
import io.etcd.recipes.common.getResponse
import io.etcd.recipes.common.pollUntil
import io.etcd.recipes.common.urls
import io.etcd.recipes.election.ElectionPaths
import io.etcd.recipes.election.LeaderSelector
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How a [LeaderSelector] reports what etcd's own access control lets it do. Its health is about
 * the leader key: a candidate that may write that key can lead, listed as a participant or not,
 * and one that may not write it can't, though its registration is accepted.
 *
 * etcd checks a transaction's permissions whether or not its guard passes, so a standby learns
 * where it stands while another candidate leads. That is why this runs against a real etcd with
 * its access control turned on, rather than against injected refusals.
 */
class ElectionPermissionFaultTests : StringSpec() {
  private val base = "/fault/${javaClass.simpleName}"

  // Tries again so soon that a short wait covers several attempts
  private val quick = ResilienceConfig(watch = WatchResilience(RetryPolicy.bounded(10_000, 50.milliseconds)))

  private fun allowWrites(
    role: String,
    key: String,
    prefix: Boolean,
  ) {
    val from = key.asByteSequence
    val to = if (prefix) OptionsUtil.prefixEndOf(from) else ByteSequence.EMPTY
    admin.authClient.roleGrantPermission(role.asByteSequence, from, to, Permission.Type.WRITE).get()
  }

  private fun allowLeading(
    role: String,
    path: String,
  ) = allowWrites(role, ElectionPaths.leaderKey(path), prefix = false)

  private fun allowRegistering(
    role: String,
    path: String,
  ) = allowWrites(role, ElectionPaths.participantsPath(path), prefix = true)

  // A client that may read the election on [path], and write what its role, [name], is then allowed to
  private fun reader(
    name: String,
    path: String,
  ): Client {
    val role = name.asByteSequence
    val from = path.asByteSequence
    with(admin.authClient) {
      roleAdd(role).get()
      roleGrantPermission(role, from, OptionsUtil.prefixEndOf(from), Permission.Type.READ).get()
      userAdd(role, password).get()
      userGrantRole(role, role).get()
    }
    return connectAs(role)
  }

  private fun candidate(
    client: Client,
    path: String,
    clientId: String,
  ) = LeaderSelector(
    client,
    path,
    takeLeadershipBlock = { it.waitUntilFinished() },
    clientId = clientId,
    resilience = quick,
  )

  private fun participants(path: String) = LeaderSelector.getParticipants(admin, path).map { it.clientId }

  init {
    "a candidate that may write only the leader key is healthy, leading or not" {
      assumeFaultInjection()
      val path = "$base/leader-key-only"
      reader("leader-only", path).use { client ->
        allowLeading("leader-only", path)
        candidate(client, path, "unlisted").use { selector ->
          candidate(admin, path, "admin").start().use { leader ->
            pollUntil(10.seconds) { leader.isLeader } shouldBe true
            selector.start()
            // Its registration, the only write it isn't allowed, has been refused several times
            pollUntil(10.seconds) { selector.exceptions.size > 3 } shouldBe true
            withClue("a standby that can take over reports ${selector.connectionState}") {
              selector.isHealthy() shouldBe true
            }
          }
          pollUntil(10.seconds) { selector.isLeader } shouldBe true
          val refusals = selector.exceptions.size
          pollUntil(10.seconds) { selector.exceptions.size > refusals + 3 } shouldBe true
          withClue("a working leader reports ${selector.connectionState}") { selector.isHealthy() shouldBe true }
          participants(path).shouldBeEmpty()
        }
      }
    }

    "a standby that may register but not lead reports LOST, and recovers once it may" {
      assumeFaultInjection()
      val path = "$base/registers-only"
      reader("registers-only", path).use { client ->
        allowRegistering("registers-only", path)
        candidate(admin, path, "admin").start().use { leader ->
          pollUntil(10.seconds) { leader.isLeader } shouldBe true
          candidate(client, path, "listed").start().use { standby ->
            pollUntil(10.seconds) { "listed" in participants(path) } shouldBe true
            withClue("a standby that can't take over reports ${standby.connectionState}") {
              pollUntil(5.seconds) { standby.connectionState == ConnectionState.LOST } shouldBe true
            }
            allowLeading("registers-only", path)
            withClue("the standby stayed LOST, though it may lead now") {
              pollUntil(10.seconds) { standby.isHealthy() } shouldBe true
            }
            withClue("the standby disturbed the leader") { leader.isLeader shouldBe true }
          }
        }
      }
    }

    "a registration that etcd accepts doesn't hide that it refuses the leader key" {
      assumeFaultInjection()
      val path = "$base/registration-renewed"
      reader("renews", path).use { client ->
        allowRegistering("renews", path)
        val states = CopyOnWriteArrayList<ConnectionState>()
        candidate(client, path, "listed").use { selector ->
          selector.start()
          pollUntil(10.seconds) { selector.connectionState == ConnectionState.LOST } shouldBe true
          pollUntil(10.seconds) { "listed" in participants(path) } shouldBe true
          Thread.sleep(300) // past the notifications of the start
          selector.addConnectionStateListener { new, _ -> states += new }

          // The registration's lease is lost, so the healer registers again
          val key = ElectionPaths.participantKey(path, "listed")
          val lease = admin.getResponse(key).kvs.single().lease
          admin.leaseClient.revoke(lease).get()
          pollUntil(20.seconds) { "listed" in participants(path) } shouldBe true
          admin.getResponse(key).kvs.single().lease shouldNotBe lease
          Thread.sleep(300)
          withClue("a candidate that can't lead reported ${states.toList()}") { states.shouldBeEmpty() }
          selector.isHealthy() shouldBe false
        }
      }
    }
  }

  // Shared by the tests, each of which runs in an instance of its own: they have one etcd container
  private companion object {
    private val ROOT = "root".asByteSequence
    private val password = randomId(16).asByteSequence

    private fun connectAs(user: ByteSequence): Client = connectToEtcd(urls) { user(user).password(password) }

    // Once this has connected, etcd wants to know who is asking
    private val admin by lazy {
      connectToEtcd(urls) { client ->
        with(client.authClient) {
          userAdd(ROOT, password).get()
          roleAdd(ROOT).get()
          userGrantRole(ROOT, ROOT).get()
          authEnable().get()
        }
      }
      connectAs(ROOT)
    }
  }
}
