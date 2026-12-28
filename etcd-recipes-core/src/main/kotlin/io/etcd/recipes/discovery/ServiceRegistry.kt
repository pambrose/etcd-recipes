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

package io.etcd.recipes.discovery

import com.google.common.collect.Maps.newConcurrentMap
import com.pambrose.common.delegate.AtomicDelegates.nonNullableReference
import io.etcd.jetcd.Client
import io.etcd.recipes.common.ConnectionState
import io.etcd.recipes.common.EstablishDeclinedException
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdRecipeException
import io.etcd.recipes.common.EtcdRecipeRuntimeException
import io.etcd.recipes.common.LeaseEvent
import io.etcd.recipes.common.LeaseListener
import io.etcd.recipes.common.PendingClose
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.RpcResilience
import io.etcd.recipes.common.SelfHealingKeepAlive
import io.etcd.recipes.common.appendToPath
import io.etcd.recipes.common.closeTogether
import io.etcd.recipes.common.deleteKey
import io.etcd.recipes.common.doesExist
import io.etcd.recipes.common.doesNotExist
import io.etcd.recipes.common.forCleanup
import io.etcd.recipes.common.putOption
import io.etcd.recipes.common.recipeKeepAlive
import io.etcd.recipes.common.setTo
import io.etcd.recipes.common.transaction
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Write-side of service discovery: register, update, unregister service instances.
 * Keeps responsibilities separate from the read-side (queries, caches, providers)
 * exposed by [ServiceDiscovery] — letting callers depend only on what they use.
 *
 * A registration whose lease can't be healed leaves [connectionState] at LOST until it is
 * registered again or unregistered.
 */
class ServiceRegistry
@JvmOverloads
constructor(
  client: Client,
  val servicePath: String,
  val leaseTtlSecs: Long = DEFAULT_TTL_SECS,
  resilience: ResilienceConfig = ResilienceConfig.DEFAULT,
) : EtcdConnector(client, resilience) {
  private val namesPath = servicePath.appendToPath("/names")
  private val serviceContextMap: ConcurrentMap<String, ServiceInstanceContext> = newConcurrentMap()
  private val leaseListeners = CopyOnWriteArrayList<LeaseListener>()

  // Serializes the lease events' effect on this registry's health with retiring a registration
  private val healthLock = Any()

  /** Registers a listener for lease lifecycle events (expiry, healing, failure). */
  fun addLeaseListener(listener: LeaseListener) {
    leaseListeners += listener
  }

  fun removeLeaseListener(listener: LeaseListener) {
    leaseListeners -= listener
  }

  init {
    require(servicePath.isNotEmpty()) { "Service base path cannot be empty" }
  }

  override val exceptionContext get() = "ServiceRegistry[$servicePath]"

  internal class ServiceInstanceContext(
    val service: ServiceInstance,
    val client: Client,
    val instancePath: String,
    private val ttl: Duration,
    private val rpc: RpcResilience,
  ) {
    // The JSON re-put on every heal; updateService refreshes it so a heal that
    // races an update never resurrects a stale payload.
    @Volatile
    var currentJson: String = service.toJson()
    var healer: SelfHealingKeepAlive by nonNullableReference()

    // Guarded by healthLock: how its lease is doing, and whether it was replaced or unregistered
    var lastLeaseEvent: LeaseEvent? = null
    var isRetired = false

    fun beginClose(): PendingClose {
      // Closing the healer stops any healing and revokes the current lease, so the
      // instance key is released promptly on unregister/close instead of lingering
      // until TTL (#7). Revoking already deletes the lease-bound key; deleteKey is
      // belt-and-suspenders, so a failure there (etcd unreachable at shutdown) must not
      // escape: the key goes with the revoked lease, or at the lease's TTL.
      val deleteRpc = rpc.forCleanup(ttl)
      val revoke = healer.beginClose()
      return PendingClose {
        revoke.await()
        runCatching { client.deleteKey(instancePath, deleteRpc) }
          .onFailure { e -> logger.debug(e) { "Best-effort delete of $instancePath failed" } }
      }
    }
  }

  /**
   * Publishes [service] until it is unregistered or this is closed. Throws when it is registered
   * already, or etcd can't be reached. A [close] while this waits for etcd ends it the same way.
   */
  @Synchronized
  @Throws(EtcdRecipeException::class)
  fun registerService(service: ServiceInstance) {
    checkCloseNotCalled()

    val instancePath = getNamesPath(service)
    val context = ServiceInstanceContext(service, client, instancePath, leaseTtlSecs.seconds, resilience.rpc)

    // Self-healing: if the instance lease expires (partition longer than the TTL),
    // the healer re-grants it and re-runs this CAS, re-registering the instance.
    // Re-registration is safe because instance ids are unique to this process; a
    // CAS loss means the key unexpectedly exists, so ownership is not reclaimed.
    try {
      context.healer = withRecipeLoggingContext {
        client.recipeKeepAlive(
          leaseTtlSecs.seconds,
          resilience.lease,
          leaseListener = { event -> onLeaseEvent(context, event) },
          rpc = closableRpc,
        ) { lease, rpc ->
          client.transaction(rpc) {
            If(instancePath.doesNotExist)
            Then(instancePath.setTo(context.currentJson, putOption { withLeaseId(lease.id) }))
          }.isSucceeded
        }
      }
    } catch (e: EstablishDeclinedException) {
      // Initial CAS lost (key already present); the healer already revoked its lease.
      logger.debug(e) { "Registration CAS lost for $instancePath" }
      throw EtcdRecipeException("Service registration failed for $instancePath: the key already exists", e)
    } catch (e: EtcdRecipeRuntimeException) {
      // Anything else is infrastructure — an unreachable etcd, an exhausted RPC
      // budget. Carrying the cause is what lets a caller tell it apart from a lost
      // CAS; without it the two are the same opaque "registration failed".
      logger.debug(e) { "Registration failed for $instancePath" }
      throw EtcdRecipeException("Service registration failed for $instancePath: ${e.message}", e)
    }

    // Only publish a fully-built context (healer set) into the map.
    // Re-registering the same instance (its key vanished, or healing gave up) replaces
    // the old context: close its healer so its keep-alive stops, but not the whole
    // context, whose delete would remove the fresh registration's key.
    serviceContextMap.put(service.id, context)?.let { replaced ->
      retire(replaced)
      runCatching { replaced.healer.close() }.onFailure { e -> recordException(e) }
    }
  }

  /**
   * Replaces the registered value of [service]. A [close] while this waits for etcd ends it with an
   * [EtcdRecipeRuntimeException].
   */
  @Synchronized
  @Throws(EtcdRecipeException::class)
  fun updateService(service: ServiceInstance) {
    checkCloseNotCalled()
    val instancePath = getNamesPath(service)
    val context = serviceContextMap[service.id]
      ?: throw EtcdRecipeException("ServiceInstance ${service.name} was not first registered with registerService()")
    val txn =
      client.transaction(closableRpc) {
        If(instancePath.doesExist)
        Then(instancePath.setTo(service.toJson(), putOption { withLeaseId(context.healer.currentLeaseId) }))
      }
    if (!txn.isSucceeded) throw EtcdRecipeException("Service update failed for $instancePath")
    context.currentJson = service.toJson()
  }

  // [context] was replaced or unregistered: its lease no longer counts toward this registry's
  // health, which may have been LOST on its account alone.
  private fun retire(context: ServiceInstanceContext) {
    synchronized(healthLock) {
      context.isRetired = true
      val remaining = serviceContextMap.values.mapNotNull { it.lastLeaseEvent }
      if (closeCalled.load() || remaining.any { it is LeaseEvent.Failed }) return
      reportStreamRetired(
        when {
          remaining.any { it is LeaseEvent.Expired } -> ConnectionState.LOST
          remaining.any { it is LeaseEvent.Suspended } -> ConnectionState.SUSPENDED
          else -> ConnectionState.RECONNECTED
        },
      )
    }
  }

  // Record lease trouble on the exceptions list the way the old keep-alive error
  // callback did, drive connection state, and forward to user listeners.
  @Suppress("TooGenericExceptionCaught")
  private fun onLeaseEvent(
    context: ServiceInstanceContext,
    event: LeaseEvent,
  ) {
    val instancePath = context.instancePath
    withRecipeLoggingContext {
      synchronized(healthLock) {
        context.lastLeaseEvent = event
        if (!context.isRetired) reportLeaseEvent(event)
      }
      when (event) {
        is LeaseEvent.Suspended -> {
          recordException(event.cause)
        }

        is LeaseEvent.Expired -> {
          event.cause?.let { recordException(it) }
          ?: run { recordException(EtcdRecipeRuntimeException("Lease for $instancePath expired; healing")) }
        }

        is LeaseEvent.Failed -> {
          recordException(
            event.cause
              ?: EtcdRecipeRuntimeException("Lease healing for $instancePath abandoned; instance is unregistered"),
          )
        }

        is LeaseEvent.Restored -> {
          logger.info {
          "Lease for $instancePath healed: ${event.oldLeaseId} -> ${event.newLeaseId}"
        }
        }
      }
      leaseListeners.forEach { listener ->
        try {
          listener.onLeaseEvent(event)
        } catch (e: Throwable) {
          logger.error(e) { "Exception in lease listener" }
          recordException(e)
        }
      }
    }
  }

  @Synchronized
  @Throws(EtcdRecipeException::class)
  fun unregisterService(service: ServiceInstance) {
    checkCloseNotCalled()
    val context = serviceContextMap[service.id]
      ?: throw EtcdRecipeException("ServiceInstance not published with registerService()")
    beginUnregister(context).await()
  }

  private fun beginUnregister(context: ServiceInstanceContext): PendingClose {
    serviceContextMap.remove(context.service.id)
    retire(context)
    return context.beginClose()
  }

  @Synchronized
  override fun doClose() =
    serviceContextMap.values.toList().closeTogether(::recordException) { context -> beginUnregister(context) }

  internal val namesBasePath: String get() = namesPath

  private fun getNamesPath(service: ServiceInstance) = namesPath.appendToPath("${service.name}/${service.id}")

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
