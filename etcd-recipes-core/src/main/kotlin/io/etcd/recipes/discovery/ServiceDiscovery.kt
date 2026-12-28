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

import com.pambrose.common.util.ensureSuffix
import io.etcd.jetcd.Client
import io.etcd.recipes.common.EtcdConnector
import io.etcd.recipes.common.EtcdConnector.Companion.DEFAULT_TTL_SECS
import io.etcd.recipes.common.EtcdRecipeException
import io.etcd.recipes.common.ResilienceConfig
import io.etcd.recipes.common.appendToPath
import io.etcd.recipes.common.asString
import io.etcd.recipes.common.getChildren
import io.etcd.recipes.common.getChildrenKeys
import io.etcd.recipes.common.getValue
import io.etcd.recipes.discovery.ServiceDiscovery.Companion.defaultClientId
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

@JvmOverloads
fun <T> withServiceDiscovery(
  client: Client,
  servicePath: String,
  leaseTtlSecs: Long = DEFAULT_TTL_SECS,
  clientId: String = defaultClientId(),
  receiver: ServiceDiscovery.() -> T,
): T = ServiceDiscovery(client, servicePath, leaseTtlSecs, clientId).use { it.receiver() }

/**
 * Façade combining the write-side ([ServiceRegistry]) and the read-side
 * (queries, caches, providers) of service discovery. New code that only
 * needs one side can depend on [ServiceRegistry], [ServiceCache], or
 * [ServiceProvider] directly without pulling in the rest.
 *
 * The registrations' health is this façade's own: a lease that expires or can't be healed shows
 * in its [connectionState], [isHealthy], and [exceptions], and reaches its listeners. One that
 * can't be healed stays LOST until the service is registered again or unregistered. A cache or
 * provider it hands out reports its health itself.
 */
class ServiceDiscovery
@JvmOverloads
constructor(
  client: Client,
  val servicePath: String,
  val leaseTtlSecs: Long = DEFAULT_TTL_SECS,
  val clientId: String = defaultClientId(),
  private val resilienceConfig: ResilienceConfig = ResilienceConfig.DEFAULT,
) : EtcdConnector(client, resilienceConfig) {
  private val registry = ServiceRegistry(client, servicePath, leaseTtlSecs, resilienceConfig)
  private val namesPath = servicePath.appendToPath("/names")
  private val serviceCacheList: MutableList<ServiceCache> = CopyOnWriteArrayList()
  private val serviceProviderList: MutableList<ServiceProvider> = CopyOnWriteArrayList()

  // How many caches and providers this façade still tracks (tests).
  internal val trackedCount: Int get() = serviceCacheList.size + serviceProviderList.size

  init {
    require(servicePath.isNotEmpty()) { "Service base path cannot be empty" }
    // Callers have no other way to see the registry
    forwardHealthOf(registry)
  }

  @Throws(EtcdRecipeException::class)
  fun registerService(service: ServiceInstance) {
    checkCloseNotCalled()
    registry.registerService(service)
  }

  @Throws(EtcdRecipeException::class)
  fun updateService(service: ServiceInstance) {
    checkCloseNotCalled()
    registry.updateService(service)
  }

  @Throws(EtcdRecipeException::class)
  fun unregisterService(service: ServiceInstance) {
    checkCloseNotCalled()
    registry.unregisterService(service)
  }

  fun serviceCache(name: String): ServiceCache {
    checkCloseNotCalled()
    val cache = ServiceCache(client, namesPath, name, resilienceConfig)
    // Forget the ones already closed, so a façade that hands out many doesn't keep them all
    serviceCacheList.removeIf { it.isClosed }
    serviceCacheList += cache
    return cache
  }

  fun <T> withServiceCache(
    name: String,
    receiver: ServiceCache.() -> T,
  ) = serviceCache(name).use { it.receiver() }

  @JvmOverloads
  fun serviceProvider(
    serviceName: String,
    strategy: ProviderStrategy = RandomStrategy,
    errorThreshold: Int = ServiceProvider.DEFAULT_ERROR_THRESHOLD,
    downPeriod: Duration = ServiceProvider.DEFAULT_DOWN_PERIOD,
  ): ServiceProvider {
    checkCloseNotCalled()
    val provider =
      ServiceProvider(client, namesPath, serviceName, strategy, errorThreshold, downPeriod, resilienceConfig)
    serviceProviderList.removeIf { it.isClosed }
    serviceProviderList += provider
    return provider
  }

  @JvmOverloads
  fun <T> withServiceProvider(
    serviceName: String,
    strategy: ProviderStrategy = RandomStrategy,
    errorThreshold: Int = ServiceProvider.DEFAULT_ERROR_THRESHOLD,
    downPeriod: Duration = ServiceProvider.DEFAULT_DOWN_PERIOD,
    receiver: ServiceProvider.() -> T,
  ): T = serviceProvider(serviceName, strategy, errorThreshold, downPeriod).use { it.receiver() }

  /**
   * The names of the services with at least one registered instance, each once, in key order. As
   * with the other queries, a [close] while it waits for etcd ends it with an
   * [io.etcd.recipes.common.EtcdRecipeRuntimeException].
   */
  fun queryForNames(): List<String> {
    checkCloseNotCalled()
    val trailingNamesPath = namesPath.ensureSuffix("/")
    // Instance keys are <namesPath>/<serviceName>/<id>
    return client
      .getChildrenKeys(namesPath, rpc = closableRpc)
      .map { it.removePrefix(trailingNamesPath).substringBefore('/') }
      .distinct()
  }

  /** The instances registered under [name]; an entry that doesn't decode is skipped and recorded. */
  fun queryForInstances(name: String): List<ServiceInstance> {
    checkCloseNotCalled()
    return client.getChildren(namesPath.appendToPath(name), rpc = closableRpc).mapNotNull { (key, value) ->
      decodeInstanceOrNull(key, value.asString) { recordException(it) }
    }
  }

  /** The instance [id] of service [name]. Throws [EtcdRecipeException] when it is absent or doesn't decode. */
  @Throws(EtcdRecipeException::class)
  fun queryForInstance(
    name: String,
    id: String,
  ): ServiceInstance {
    checkCloseNotCalled()
    val path = namesPath.appendToPath("$name/$id")
    val json = client.getValue(path, closableRpc)?.asString
      ?: throw EtcdRecipeException("ServiceInstance $path not present")
    return try {
      ServiceInstance.toObject(json)
    } catch (e: IllegalArgumentException) {
      // A SerializationException, or a failed init check
      throw EtcdRecipeException("ServiceInstance $path is malformed", e)
    }
  }

  @Synchronized
  override fun doClose() {
    // Close all child caches and providers tracked by this façade.
    serviceCacheList.forEach { val _ = runCatching { it.close() } }
    serviceProviderList.forEach { val _ = runCatching { it.close() } }
    registry.close()
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    internal fun defaultClientId() = defaultClientId(ServiceDiscovery::class.simpleName!!)
  }
}
