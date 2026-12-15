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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link NetworkProvider} defaults: stubs fail closed with stable, non-retryable
 * {@code UNSUPPORTED} diagnostics instead of silently claiming success.
 */
class NetworkProviderContractTest {

  private NetworkProvider stub() {
    return new NetworkProvider() {
      @Override
      public String id() {
        return "test-stub";
      }

      @Override
      public CompletableFuture<String> createSubnetSegment(SubnetSpec spec) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stub"));
      }

      @Override
      public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stub"));
      }

      @Override
      public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(NicAttachmentRef ref) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stub"));
      }
    };
  }

  @Test
  void defaultCapabilitiesAdvertiseNothing() {
    NetworkCapabilities capabilities = stub().capabilities();
    assertFalse(capabilities.sdnSupported());
    assertFalse(capabilities.bridgeVlanSupported());
    assertFalse(capabilities.supportsMode("SDN"));
    assertFalse(capabilities.supportsMode("BRIDGE_VLAN"));
  }

  @Test
  void defaultValidateFabricFailsClosedUnsupported() {
    FabricValidationRequest request =
        new FabricValidationRequest(
            UUID.randomUUID(), UUID.randomUUID(), "BRIDGE", "TENANT_OVERLAY", "vmbr0", null, null);
    CompletionException failure =
        assertThrows(CompletionException.class, () -> stub().validateFabric(request).join());
    NetworkProviderException typed =
        assertInstanceOf(NetworkProviderException.class, failure.getCause());
    assertEquals(ProviderErrorCategory.UNSUPPORTED, typed.getCategory());
    assertFalse(typed.isRetryable());
  }

  @Test
  void defaultObserveSubnetFailsClosedUnsupported() {
    CompletionException failure =
        assertThrows(CompletionException.class, () -> stub().observeSubnet("handle").join());
    NetworkProviderException typed =
        assertInstanceOf(NetworkProviderException.class, failure.getCause());
    assertEquals(ProviderErrorCategory.UNSUPPORTED, typed.getCategory());
    assertFalse(typed.isRetryable());
  }

  @Test
  void errorCategoriesCarryExpectedRetryability() {
    assertTrue(
        new NetworkProviderException(ProviderErrorCategory.UNAVAILABLE, "down").isRetryable());
    assertTrue(
        new NetworkProviderException(ProviderErrorCategory.TIMEOUT_UNKNOWN, "lost").isRetryable());
    assertFalse(
        new NetworkProviderException(ProviderErrorCategory.INVALID_CONFIGURATION, "bad")
            .isRetryable());
    assertFalse(
        new NetworkProviderException(ProviderErrorCategory.CONFLICT, "collision").isRetryable());
    assertFalse(
        new NetworkProviderException(ProviderErrorCategory.PERMISSION_DENIED, "denied")
            .isRetryable());
  }

  @Test
  void capabilityModeMatching() {
    NetworkCapabilities capabilities =
        new NetworkCapabilities(
            true,
            false,
            true,
            false,
            false,
            List.of("simple", "vlan"),
            List.of(),
            List.of("PROXMOX_DHCP"));
    assertTrue(capabilities.supportsMode("SDN"));
    assertTrue(capabilities.supportsMode("sdn"));
    assertFalse(capabilities.supportsMode("BRIDGE_VLAN"));
    assertFalse(capabilities.supportsMode("EVPN"));
  }

  @Test
  void stableHandleReturnedForIdenticalCreate() {
    // Providers must return the same handle when create is retried for the same subnet
    // (adopt-on-retry); this pins the expectation the group-2 handle codec relies on.
    SubnetSpec spec =
        new SubnetSpec(
            UUID.randomUUID(),
            "subnet-a",
            "10.20.0.0/24",
            "10.20.0.1",
            List.of(),
            "zone",
            "VXLAN",
            UUID.randomUUID(),
            UUID.randomUUID(),
            Map.of(),
            List.of(),
            null);
    NetworkProvider idempotent =
        new NetworkProvider() {
          @Override
          public String id() {
            return "test-idempotent";
          }

          @Override
          public CompletableFuture<String> createSubnetSegment(SubnetSpec s) {
            return CompletableFuture.completedFuture("muxon-subnet-" + s.subnetId());
          }

          @Override
          public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
            return CompletableFuture.completedFuture(null);
          }

          @Override
          public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(
              NicAttachmentRef ref) {
            return CompletableFuture.completedFuture(
                ResolvedNicAttachment.network("muxon-subnet-" + ref.subnetId()));
          }
        };
    String first = idempotent.createSubnetSegment(spec).join();
    String second = idempotent.createSubnetSegment(spec).join();
    assertEquals(first, second);
  }
}
