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

import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import io.etcd.jetcd.KV
import io.etcd.jetcd.Lease
import io.etcd.jetcd.Lock
import io.etcd.jetcd.Txn
import io.etcd.jetcd.Watch
import io.etcd.jetcd.kv.DeleteResponse
import io.etcd.jetcd.kv.GetResponse
import io.etcd.jetcd.kv.TxnResponse
import io.etcd.jetcd.lease.LeaseGrantResponse
import io.etcd.jetcd.lease.LeaseKeepAliveResponse
import io.etcd.jetcd.lease.LeaseRevokeResponse
import io.etcd.jetcd.lock.LockResponse
import io.etcd.jetcd.lock.UnlockResponse
import io.etcd.jetcd.op.Cmp
import io.etcd.jetcd.op.Op
import io.etcd.jetcd.options.GetOption
import io.etcd.jetcd.options.WatchOption
import io.etcd.jetcd.support.CloseableClient
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * A real [Client] that runs a one-shot hook at a chosen jetcd call, so a test can land
 * an action — typically a recipe's `close()` — at an exact point inside a recipe method
 * instead of racing it with sleeps. Each hook fires once, on the calling thread, and is
 * then cleared. Everything else goes straight to [delegate].
 */
class HookedClient(
  private val delegate: Client,
) : Client by delegate {
  /** Runs before the next `kvClient.txn()`. */
  val beforeTxn = AtomicReference<(() -> Unit)?>(null)

  /** What the KV faults below fail a call with. */
  val kvFaultStatus = AtomicReference(Status.UNAVAILABLE)

  /** How many transactions have been committed through this client. */
  val txnCount = AtomicInt(0)

  /**
   * When set, the next transaction commits in etcd but its response is replaced by a failure,
   * as when a response is lost after the commit (an ambiguous outcome). Then it clears.
   */
  val loseNextTxnResponse = AtomicBoolean(false)

  /** Every `kvClient.get(key, option)` call's key and option, in order. */
  val getOptions = CopyOnWriteArrayList<Pair<String, GetOption>>()

  /** Runs before the next `kvClient.get(key, option)`. */
  val beforeGet = AtomicReference<(() -> Unit)?>(null)

  /**
   * Runs after the next `kvClient.get(key, option)` has its response, before the caller
   * sees it. (That call blocks for the response, so the hook never runs on a gRPC thread.)
   */
  val afterGet = AtomicReference<(() -> Unit)?>(null)

  /** While set, `kvClient.get(key, option)` calls and transaction commits fail. */
  val refuseKv = AtomicBoolean(false)

  /** The next this-many `kvClient.get(key, option)` calls or transaction commits fail. */
  val refuseKvCalls = AtomicInt(0)

  /** While set, only transaction commits fail: a client whose role can read but not write. */
  val refuseTxns = AtomicBoolean(false)

  /** While set, `kvClient.get(key, option)` calls and transaction commits never complete. */
  val hangKv = AtomicBoolean(false)

  /**
   * While set, etcd is unreachable: no KV, lease, or lock call completes. Watches and lease renewals
   * that were already set up go on, so a test can tell the calls' effects from those of a lost lease.
   */
  val isUnreachable = AtomicBoolean(false)

  /** How many lease revokes were made while [isUnreachable]. */
  val unansweredRevokes = AtomicInt(0)

  /** Makes etcd unreachable from the call that next runs [hook], one of this client's; the latch opens then. */
  fun unreachableFrom(hook: AtomicReference<(() -> Unit)?>): CountDownLatch {
    val reached = CountDownLatch(1)
    hook.store {
      isUnreachable.store(true)
      reached.countDown()
    }
    return reached
  }

  private fun <T> unanswered(): CompletableFuture<T>? = if (isUnreachable.load()) CompletableFuture() else null

  /**
   * When set, the next transaction's caller sees a failure at once, but the transaction itself
   * is still on its way: it commits when the test runs [commitDeferredTxn]. Then it clears.
   */
  val deferNextTxn = AtomicBoolean(false)
  private val deferredTxn = AtomicReference<Txn?>(null)

  /** Commits the transaction [deferNextTxn] held back; whether its guard still passed. */
  fun commitDeferredTxn(): Boolean {
    val txn = checkNotNull(deferredTxn.exchange(null)) { "no transaction was deferred" }
    return txn.commit().get().isSucceeded
  }

  /** Runs before the next single-key `kvClient.delete(key)`. */
  val beforeDelete = AtomicReference<(() -> Unit)?>(null)

  /** Runs before the next single-argument `leaseClient.grant(ttl)`. */
  val beforeLeaseGrant = AtomicReference<(() -> Unit)?>(null)

  /** While set, `leaseClient.grant(ttl)` returns a future that never completes (an etcd brownout). */
  val hangLeaseGrants = AtomicBoolean(false)

  /** The next this-many `leaseClient.revoke(id)` calls fail with UNAVAILABLE. */
  val failLeaseRevokes = AtomicInt(0)

  /**
   * While set, `leaseClient.keepAlive(id, observer)` renews nothing: its observer goes to
   * [stalledKeepAlives], through which a test can report the lease expired.
   */
  val stallKeepAlives = AtomicBoolean(false)
  val stalledKeepAlives = CopyOnWriteArrayList<StreamObserver<LeaseKeepAliveResponse>>()

  /** While set, `lockClient.lock(name, leaseId)` fails with this. */
  val failLocks = AtomicReference<Throwable?>(null)

  /** Runs after the next `lockClient.lock(name, leaseId)` is sent, before the caller has its future. */
  val afterLock = AtomicReference<(() -> Unit)?>(null)

  /** Every `watchClient.watch(key, option, listener)` call's key and option, in order. */
  val watchOptions = CopyOnWriteArrayList<Pair<String, WatchOption>>()

  /** Runs before the next `watchClient.watch(key, option, listener)` is sent. */
  val beforeWatch = AtomicReference<(() -> Unit)?>(null)

  /** Runs after the next `watchClient.watch(key, option, listener)` returns its watcher. */
  val afterWatch = AtomicReference<(() -> Unit)?>(null)

  private fun <T> refused(
    what: String,
    status: Status = kvFaultStatus.load(),
  ): CompletableFuture<T> = CompletableFuture.failedFuture(StatusRuntimeException(status.withDescription(what)))

  // The outcome a KV fault gives a call instead of sending it, or null when none applies
  private fun <T> kvFault(): CompletableFuture<T>? =
    when {
      hangKv.load() || isUnreachable.load() -> CompletableFuture()
      refuseKv.load() || refuseKvCalls.fetchAndDecrement() > 0 -> refused("call refused")
      else -> null
    }

  private val kv =
    object : KV by delegate.kvClient {
      override fun txn(): Txn {
        beforeTxn.exchange(null)?.invoke()
        return CountingTxn(delegate.kvClient.txn())
      }

      @Suppress("ReturnCount")
      override fun get(
        key: ByteSequence,
        option: GetOption,
      ): CompletableFuture<GetResponse> {
        beforeGet.exchange(null)?.invoke()
        getOptions += key.asString to option
        kvFault<GetResponse>()?.let { return it }
        val after = afterGet.exchange(null) ?: return delegate.kvClient.get(key, option)
        val response = delegate.kvClient.get(key, option).get()
        after()
        return CompletableFuture.completedFuture(response)
      }

      override fun delete(key: ByteSequence): CompletableFuture<DeleteResponse> {
        beforeDelete.exchange(null)?.invoke()
        return unanswered() ?: delegate.kvClient.delete(key)
      }
    }

  private val lease =
    object : Lease by delegate.leaseClient {
      override fun grant(ttl: Long): CompletableFuture<LeaseGrantResponse> {
        beforeLeaseGrant.exchange(null)?.invoke()
        if (hangLeaseGrants.load()) return CompletableFuture()
        return unanswered() ?: delegate.leaseClient.grant(ttl)
      }

      // A lease healer's re-grant
      override fun grant(
        ttl: Long,
        timeout: Long,
        unit: TimeUnit,
      ): CompletableFuture<LeaseGrantResponse> = unanswered() ?: delegate.leaseClient.grant(ttl, timeout, unit)

      override fun keepAliveOnce(leaseId: Long): CompletableFuture<LeaseKeepAliveResponse> =
        unanswered() ?: delegate.leaseClient.keepAliveOnce(leaseId)

      override fun revoke(leaseId: Long): CompletableFuture<LeaseRevokeResponse> =
        if (failLeaseRevokes.fetchAndDecrement() > 0) {
          refused("revoke refused", Status.UNAVAILABLE)
        } else {
          unanswered<LeaseRevokeResponse>()?.also { unansweredRevokes.incrementAndFetch() }
            ?: delegate.leaseClient.revoke(leaseId)
        }

      override fun keepAlive(
        leaseId: Long,
        observer: StreamObserver<LeaseKeepAliveResponse>,
      ): CloseableClient {
        if (!stallKeepAlives.load()) return delegate.leaseClient.keepAlive(leaseId, observer)
        stalledKeepAlives += observer
        return object : CloseableClient {}
      }
    }

  private val watch =
    object : Watch by delegate.watchClient {
      override fun watch(
        key: ByteSequence,
        option: WatchOption,
        listener: Watch.Listener,
      ): Watch.Watcher {
        beforeWatch.exchange(null)?.invoke()
        watchOptions += key.asString to option
        return delegate.watchClient.watch(key, option, listener).also { afterWatch.exchange(null)?.invoke() }
      }
    }

  override fun getKVClient(): KV = kv

  // Returns itself from the builder calls, so commit() comes back through here.
  private inner class CountingTxn(
    private val real: Txn,
  ) : Txn {
    override fun If(vararg cmps: Cmp): Txn = also { real.If(*cmps) }

    override fun Then(vararg ops: Op): Txn = also { real.Then(*ops) }

    override fun Else(vararg ops: Op): Txn = also { real.Else(*ops) }

    @Suppress("ReturnCount")
    override fun commit(): CompletableFuture<TxnResponse> {
      txnCount.incrementAndFetch()
      kvFault<TxnResponse>()?.let { return it }
      if (refuseTxns.load()) return refused("write refused")
      if (deferNextTxn.compareAndSet(true, false)) {
        deferredTxn.store(real)
        return refused("no answer")
      }
      val committed = real.commit()
      if (!loseNextTxnResponse.compareAndSet(true, false)) return committed
      return committed.thenCompose { refused("response lost") }
    }
  }

  override fun getLeaseClient(): Lease = lease

  private val lock =
    object : Lock by delegate.lockClient {
      override fun lock(
        name: ByteSequence,
        leaseId: Long,
      ): CompletableFuture<LockResponse> {
        val fault = failLocks.load()?.let { CompletableFuture.failedFuture(it) } ?: unanswered<LockResponse>()
        if (fault != null) return fault
        return delegate.lockClient.lock(name, leaseId).also { afterLock.exchange(null)?.invoke() }
      }

      override fun unlock(lockKey: ByteSequence): CompletableFuture<UnlockResponse> =
        unanswered() ?: delegate.lockClient.unlock(lockKey)
    }

  override fun getLockClient(): Lock = lock

  override fun getWatchClient(): Watch = watch
}
