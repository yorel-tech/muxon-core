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

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * SPI for network provider implementations.
 *
 * <p>Backed by fabric_network context; each provider type (Libvirt, Proxmox, Kubernetes) implements
 * this interface to manage virtual network segments and NIC attachments.
 *
 * <p>Core lifecycle ({@link #createSubnetSegment}, {@link #deleteSubnetSegment}, {@link
 * #resolveNicAttachment}, {@link #applyNicPolicy}) is async and retry-safe: handles are stable so a
 * retried create adopts the already-created segment instead of duplicating it. Capability discovery
 * ({@link #capabilities}), fabric validation ({@link #validateFabric}), and observed-state reads
 * ({@link #observeSubnet}) default to fail-closed {@code UNSUPPORTED} so stubs can never silently
 * claim success.
 */
public interface NetworkProvider {

  /** Get the unique identifier for this provider implementation. */
  String id();

  /**
   * Create a virtual network segment for the given subnet specification.
   *
   * @param spec Subnet specification with CIDR, fabric network handle, etc.
   * @return Provider-assigned handle for the created segment (stored as subnet.provider_handle)
   */
  CompletableFuture<String> createSubnetSegment(SubnetSpec spec);

  /**
   * Delete a previously provisioned subnet segment.
   *
   * @param providerHandle The provider handle returned by {@link #createSubnetSegment}
   */
  CompletableFuture<Void> deleteSubnetSegment(String providerHandle);

  /**
   * Remove what a failed {@link #createSubnetSegment} may have left behind. There is no handle in
   * that case, so the provider finds its objects by their names and proves that it owns them.
   */
  default CompletableFuture<Void> deleteUnfinishedSegment(SubnetSpec spec) {
    return CompletableFuture.completedFuture(null);
  }

  /**
   * Resolve a NIC attachment reference to a provider-specific network configuration. Used by the VM
   * provisioning flow to pass the correct network source to the provider driver.
   *
   * @param ref NIC attachment reference containing subnet context
   * @return Resolved attachment with provider-specific bridge, VNet, or network name
   */
  CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(NicAttachmentRef ref);

  /**
   * Apply security group enforcement rules at the virtual NIC level. Called after VM NIC attachment
   * to enforce micro-segmentation policies.
   *
   * @param vmExternalId Provider-assigned VM identifier
   * @param nicMacAddress MAC address of the virtual NIC
   * @param securityGroupRules Serialized rules to apply (nftables/iptables format)
   */
  default CompletableFuture<Void> applyNicPolicy(
      String vmExternalId, String nicMacAddress, List<String> securityGroupRules) {
    return CompletableFuture.completedFuture(null);
  }

  /**
   * Declared capabilities of this provider. Orchestration rejects requests for unadvertised modes
   * before invoking any mutating operation.
   */
  default NetworkCapabilities capabilities() {
    return NetworkCapabilities.none();
  }

  /**
   * Validate that a fabric is usable on every eligible node (bridge presence, VLAN awareness, SDN
   * availability, MTU). Default fails closed so providers must opt in explicitly.
   */
  default CompletableFuture<FabricValidationResult> validateFabric(
      FabricValidationRequest request) {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "validateFabric is not supported by provider " + id()));
  }

  /**
   * Creates the zone for a provider network, or adjusts it to the nodes that the cluster has now.
   *
   * @param beforeCreate called right before the zone is created, to record that it is Muxon's
   */
  default CompletableFuture<ManagedZone> ensureManagedZone(
      ManagedZoneSpec spec, Runnable beforeCreate) {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "managed zones are not supported by provider " + id()));
  }

  /** Deletes a zone that Muxon created. Succeeds when it is gone already. */
  default CompletableFuture<Void> deleteManagedZone(ManagedZoneSpec spec) {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "managed zones are not supported by provider " + id()));
  }

  /**
   * Read observed provider state for a handle (existence, convergence, fingerprint). Used by
   * reconciliation to detect drift without mutating anything.
   */
  default CompletableFuture<ObservedNetworkState> observeSubnet(String providerHandle) {
    return CompletableFuture.failedFuture(
        new NetworkProviderException(
            ProviderErrorCategory.UNSUPPORTED,
            "observeSubnet is not supported by provider " + id()));
  }
}
