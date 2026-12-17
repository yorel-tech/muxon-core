/*
 * Copyright 2026 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.providers.network;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Provider-scoped resolver for network and edge providers with five-minute instance caching.
 *
 * <p>Mirrors {@code TenantAwareVmProviderRegistry}: instances are cached per infrastructure
 * provider UUID so per-cluster endpoint/credential state is never shared, and recreated after TTL
 * expiry so rotated credentials and config changes take effect without restarts.
 *
 * <p>Callers supply a factory lambda that knows how to build the provider for the id (wiring in
 * {@code core-worker} maps provider type to Libvirt/Proxmox implementations). When a fresh cached
 * entry exists the factory is not invoked.
 */
@Component
public class TenantAwareNetworkProviderRegistry {

  private static final Logger logger =
      LoggerFactory.getLogger(TenantAwareNetworkProviderRegistry.class);

  /** Cache TTL matching the VM provider registry: five minutes. */
  public static final long CACHE_TTL_MS = 300_000L;

  private record CachedNetwork(NetworkProvider provider, long expireAt) {}

  private record CachedEdge(EdgeNetworkProvider provider, long expireAt) {}

  private final Map<UUID, CachedNetwork> networkCache = new ConcurrentHashMap<>();
  private final Map<String, CachedEdge> edgeCache = new ConcurrentHashMap<>();

  /**
   * Resolve the network provider for an infrastructure provider id, using the cache when fresh.
   *
   * @param providerId infrastructure provider UUID
   * @param factory builds the provider on a cache miss or expiry
   */
  public NetworkProvider getNetworkProvider(UUID providerId, Supplier<NetworkProvider> factory) {
    long now = System.currentTimeMillis();
    CachedNetwork cached = networkCache.get(providerId);
    if (cached != null && cached.expireAt() > now) {
      return cached.provider();
    }
    NetworkProvider created = factory.get();
    networkCache.put(providerId, new CachedNetwork(created, now + CACHE_TTL_MS));
    logger.debug("Resolved network provider for providerId={}", providerId);
    return created;
  }

  /**
   * Resolve the edge provider for a provider + edge-node pair, using the cache when fresh.
   *
   * @param providerId infrastructure provider UUID
   * @param edgeNodeId registered edge node UUID
   * @param factory builds the edge provider on a cache miss or expiry
   */
  public EdgeNetworkProvider getEdgeProvider(
      UUID providerId, UUID edgeNodeId, Supplier<EdgeNetworkProvider> factory) {
    String key = providerId + "/" + edgeNodeId;
    long now = System.currentTimeMillis();
    CachedEdge cached = edgeCache.get(key);
    if (cached != null && cached.expireAt() > now) {
      return cached.provider();
    }
    EdgeNetworkProvider created = factory.get();
    edgeCache.put(key, new CachedEdge(created, now + CACHE_TTL_MS));
    logger.debug("Resolved edge provider for providerId={} edgeNodeId={}", providerId, edgeNodeId);
    return created;
  }

  /** Evict cached network/edge entries (credential rotation, tests). */
  public void invalidateNetworkProvider(UUID providerId) {
    networkCache.remove(providerId);
  }

  public void invalidateEdgeProvider(UUID providerId, UUID edgeNodeId) {
    edgeCache.remove(providerId + "/" + edgeNodeId);
  }

  public void clearAll() {
    networkCache.clear();
    edgeCache.clear();
  }
}
