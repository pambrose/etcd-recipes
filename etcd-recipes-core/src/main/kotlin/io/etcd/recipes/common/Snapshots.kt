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

/**
 * A copy of this collection, for one that other threads change meanwhile. Kotlin's `toList()` isn't
 * safe there: it reads the size first, and if that is 1 it takes the only element, which throws when
 * another thread has just removed it. A plain loop over a concurrent collection needs no copy.
 */
internal fun <T> Collection<T>.snapshot(): List<T> = ArrayList(this)

/** A copy of this map, for one that other threads change meanwhile; `toMap()` has the same flaw as `toList()`. */
internal fun <K, V> Map<K, V>.snapshot(): Map<K, V> = LinkedHashMap(this)
