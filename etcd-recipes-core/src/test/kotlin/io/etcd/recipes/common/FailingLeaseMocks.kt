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
import io.etcd.jetcd.KV
import io.etcd.jetcd.KeyValue
import io.etcd.jetcd.Lease
import io.etcd.jetcd.Txn
import io.etcd.jetcd.common.exception.ErrorCode
import io.etcd.jetcd.common.exception.EtcdExceptionFactory
import io.etcd.jetcd.kv.GetResponse
import io.etcd.jetcd.kv.TxnResponse
import io.etcd.jetcd.lease.LeaseGrantResponse
import io.etcd.jetcd.lease.LeaseRevokeResponse
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture

/** What etcd answers a renewal of a lease that has expired or was revoked with. */
internal fun leaseNotFound() =
  EtcdExceptionFactory.newEtcdException(ErrorCode.NOT_FOUND, "etcdserver: requested lease not found")

/** A granted lease with the recipes' default TTL. */
internal fun grantedLease(leaseId: Long): LeaseGrantResponse =
  mockk {
    every { id } returns leaseId
    every { ttl } returns EtcdConnector.DEFAULT_TTL_SECS
  }

/**
 * MockK fixture for a [Client] whose every transaction reports failure and whose
 * lease grant returns [leaseId]. Drives a recipe's "lease granted, then CAS fails"
 * path so a test can assert the lease is revoked. Expose [lease] so the caller can
 * `verify { lease.revoke(leaseId) }`. A failed transaction's `Else` read finds a key
 * created at revision 1, bound to no lease; a plain read finds none.
 */
internal class FailingLeaseMocks(
  val leaseId: Long,
) {
    val lease = mockk<Lease>()
    val client: Client

    init {
        val txn = mockk<Txn>()
        val createdAtOne =
            mockk<KeyValue> {
                every { createRevision } returns 1L
                every { lease } returns 0L
            }
        val existing = mockk<GetResponse> { every { kvs } returns [createdAtOne] }
        val failedTxn =
            mockk<TxnResponse> {
                every { isSucceeded } returns false
                every { getResponses } returns [existing]
            }
        every { txn.If(*anyVararg()) } returns txn
        every { txn.Then(*anyVararg()) } returns txn
        every { txn.Else(*anyVararg()) } returns txn
        every { txn.commit() } returns CompletableFuture.completedFuture(failedTxn)

        // Presence checks are count-only reads: no key is there
        val absent =
            mockk<GetResponse> {
                every { kvs } returns emptyList()
                every { isMore } returns false
                every { count } returns 0L
            }
        val kv =
            mockk<KV> {
                every { txn() } returns txn
                every { get(any(), any()) } returns CompletableFuture.completedFuture(absent)
            }

        val granted = grantedLease(leaseId)
        every { lease.grant(any()) } returns CompletableFuture.completedFuture(granted)
        every { lease.revoke(leaseId) } returns CompletableFuture.completedFuture(mockk<LeaseRevokeResponse>())

        client =
            mockk {
                every { kvClient } returns kv
                every { leaseClient } returns lease
            }
    }
}
