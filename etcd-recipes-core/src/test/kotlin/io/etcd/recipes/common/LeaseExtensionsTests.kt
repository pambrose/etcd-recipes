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
import io.etcd.jetcd.Lease
import io.etcd.jetcd.common.exception.ErrorCode
import io.etcd.jetcd.common.exception.EtcdExceptionFactory
import io.etcd.jetcd.lease.LeaseKeepAliveResponse
import io.etcd.jetcd.support.CloseableClient
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.concurrent.CompletableFuture

class LeaseExtensionsTests : StringSpec() {
    // A Client whose leaseClient.keepAlive captures the StreamObserver jetcd would
    // normally drive, so a test can fire onError/onCompleted by hand and assert that
    // keepAlive's onKeepAliveError callback is invoked.
    private fun capturingClient(
      leaseId: Long,
      observerSlot: CapturingSlot<StreamObserver<LeaseKeepAliveResponse>>,
    ): Client {
        val leaseMock = mockk<Lease>()
        every {
            leaseMock.keepAlive(eq(leaseId), capture(observerSlot))
        } returns mockk<CloseableClient>(relaxed = true)
        return mockk { every { leaseClient } returns leaseMock }
    }

    init {
        // It runs on cleanup paths, which shouldn't sit through retries: the lease's TTL is the fallback
        "leaseRevoke swallows a failure without a retry" {
            val lease = mockk<Lease> {
                every { revoke(5L) } returns CompletableFuture.failedFuture(StatusRuntimeException(Status.UNAVAILABLE))
            }
            mockk<Client> { every { leaseClient } returns lease }.leaseRevoke(grantedLease(5L))
            verify(exactly = 1) { lease.revoke(5L) }
        }

        // Only a lost lease (NOT_FOUND) means renewal stopped; a transient stream error
        // is restarted by jetcd itself (see KeepAliveReportingTests).
        "keepAlive surfaces a lost-lease stream error through onKeepAliveError" {
            val observerSlot = slot<StreamObserver<LeaseKeepAliveResponse>>()
            val client = capturingClient(leaseId = 5L, observerSlot = observerSlot)

            val recorded: MutableList<Throwable> = []
            client.keepAlive(grantedLease(5L)) { recorded += it }

            val gone = EtcdExceptionFactory.newEtcdException(
              ErrorCode.NOT_FOUND,
              "etcdserver: requested lease not found",
            )
            observerSlot.captured.onError(gone)

            recorded shouldContainExactly [gone]
        }

        // onCompleted carries no throwable, so keepAlive synthesizes an
        // EtcdRecipeRuntimeException — an unexpected completion means renewal
        // stopped (it never fires on our own CloseableClient.close()).
        "keepAlive surfaces an unexpected completion through onKeepAliveError" {
            val observerSlot = slot<StreamObserver<LeaseKeepAliveResponse>>()
            val client = capturingClient(leaseId = 6L, observerSlot = observerSlot)

            val recorded: MutableList<Throwable> = []
            client.keepAlive(grantedLease(6L)) { recorded += it }

            observerSlot.captured.onCompleted()

            recorded.size shouldBe 1
            recorded.first().shouldBeInstanceOf<EtcdRecipeRuntimeException>()
        }

        // The default no-op callback must not blow up — guards backward compat for
        // existing callers that pass no callback.
        "keepAlive with the default callback ignores stream errors" {
            val observerSlot = slot<StreamObserver<LeaseKeepAliveResponse>>()
            val client = capturingClient(leaseId = 7L, observerSlot = observerSlot)

            client.keepAlive(grantedLease(7L))

            observerSlot.captured.onError(RuntimeException("ignored"))
            observerSlot.captured.onCompleted()
        }
    }
}
