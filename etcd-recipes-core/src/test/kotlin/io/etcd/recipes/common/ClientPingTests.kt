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
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds

/** [Client.ping] probes reachability: true against a live cluster, false once the client is closed. */
class ClientPingTests : StringSpec() {
  init {
    "ping returns true against a reachable cluster" {
      connectToEtcd(urls).use { client ->
        // More than one try: on a busy machine, a new client's first call can outlast a ping's 2 seconds
        pollUntil(30.seconds) { client.ping() } shouldBe true
      }
    }

    "ping returns false for a closed client instead of throwing" {
      val client = connectToEtcd(urls)
      client.close()
      client.ping() shouldBe false
    }
  }
}
