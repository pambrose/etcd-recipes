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

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * A close whose requests have been sent, and which has only the answers to wait for. Doing the two
 * steps apart lets several be closed at the same time: see [EtcdConnector.closeTogether].
 */
internal fun interface PendingClose {
  /** Waits for the answers. Returns whether etcd confirmed the close; never throws because it didn't. */
  fun await(): Boolean

  companion object {
    /** The close of something that is closed already. */
    val DONE = PendingClose { true }
  }
}

/** This close, then [fallback] if etcd didn't confirm it: a second way to give up the same thing, best-effort too. */
internal fun PendingClose.orElse(fallback: () -> Unit): PendingClose =
  PendingClose {
    await() || runCatching(fallback).onFailure { e -> logger.debug(e) { "A close's fallback failed" } }.isSuccess
  }
