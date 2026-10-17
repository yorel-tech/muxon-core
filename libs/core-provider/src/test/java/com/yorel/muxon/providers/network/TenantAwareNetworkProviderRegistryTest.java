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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies provider-scoped isolation and five-minute cached resolution: two provider records get
 * isolated instances, repeat lookups reuse the entry, and expiry/invalidation recreates it.
 */
class TenantAwareNetworkProviderRegistryTest {

  private NetworkProvider stub(String tag) {
    return new NetworkProvider() {
      @Override
      public String id() {
        return "test-" + tag;
      }

      @Override
      public CompletableFuture<String> createSubnetSegment(SubnetSpec spec) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
        throw new UnsupportedOperationException("stub");
      }

      @Override
      public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(NicAttachmentRef ref) {
        throw new UnsupportedOperationException("stub");
      }
    };
  }

  @Test
  void twoProviderRecordsResolveIsolatedInstances() {
    TenantAwareNetworkProviderRegistry registry = new TenantAwareNetworkProviderRegistry();
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    NetworkProvider a = registry.getNetworkProvider(first, () -> stub("a"));
    NetworkProvider b = registry.getNetworkProvider(second, () -> stub("b"));
    assertNotSame(a, b);
    assertEquals("test-a", a.id());
    assertEquals("test-b", b.id());
  }

  @Test
  void repeatLookupReusesCachedInstance() {
    TenantAwareNetworkProviderRegistry registry = new TenantAwareNetworkProviderRegistry();
    UUID providerId = UUID.randomUUID();
    AtomicInteger builds = new AtomicInteger();
    NetworkProvider first =
        registry.getNetworkProvider(
            providerId,
            () -> {
              builds.incrementAndGet();
              return stub("cached");
            });
    NetworkProvider second = registry.getNetworkProvider(providerId, () -> stub("fresh"));
    assertSame(first, second);
    assertEquals(1, builds.get());
  }

  @Test
  void invalidationForcesRecreate() {
    TenantAwareNetworkProviderRegistry registry = new TenantAwareNetworkProviderRegistry();
    UUID providerId = UUID.randomUUID();
    NetworkProvider first = registry.getNetworkProvider(providerId, () -> stub("one"));
    registry.invalidateNetworkProvider(providerId);
    NetworkProvider second = registry.getNetworkProvider(providerId, () -> stub("two"));
    assertNotSame(first, second);
    assertEquals("test-two", second.id());
  }

  @Test
  @SuppressWarnings("unchecked")
  void expiredEntryIsRecreated() throws Exception {
    TenantAwareNetworkProviderRegistry registry = new TenantAwareNetworkProviderRegistry();
    UUID providerId = UUID.randomUUID();
    NetworkProvider first = registry.getNetworkProvider(providerId, () -> stub("one"));

    // Age the cached entry past the TTL via reflection (no waiting five minutes).
    Field cacheField =
        TenantAwareNetworkProviderRegistry.class.getDeclaredField("networkCache");
    cacheField.setAccessible(true);
    Map<UUID, Object> cache = (Map<UUID, Object>) cacheField.get(registry);
    Class<?> entryClass =
        Class.forName(
            "com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry$CachedNetwork");
    Constructor<?> ctor = entryClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    cache.put(providerId, ctor.newInstance(first, System.currentTimeMillis() - 1));

    AtomicInteger builds = new AtomicInteger();
    NetworkProvider second =
        registry.getNetworkProvider(
            providerId,
            () -> {
              builds.incrementAndGet();
              return stub("two");
            });
    assertNotSame(first, second);
    assertEquals(1, builds.get());
  }

  @Test
  void cacheTtlIsFiveMinutes() {
    assertEquals(300_000L, TenantAwareNetworkProviderRegistry.CACHE_TTL_MS);
  }
}
