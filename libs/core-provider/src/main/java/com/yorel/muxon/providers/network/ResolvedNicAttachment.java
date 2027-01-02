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

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * Result of resolving a VM NIC attachment to a provider-specific network handle.
 *
 * <p>Provider-neutral enriched contract (implement-proxmox-networking 1.1): every resolved NIC
 * carries the attachment identity plus the fields Proxmox and Libvirt renderers need — VLAN tag,
 * device model, MAC, firewall enablement, rate limit, MTU, and opaque provider metadata.
 *
 * <p>Legacy {@code network(...)}/{@code bridge(...)} factories keep their previous meaning and fill
 * the new fields with safe defaults, so existing Libvirt call sites compile unchanged.
 */
public record ResolvedNicAttachment(
    AttachmentType attachmentType,
    String networkName,
    String bridgeName,
    Integer vlanTag,
    String model,
    String macAddress,
    boolean firewallEnabled,
    Integer rateLimitMbps,
    Integer mtu,
    Map<String, String> providerMetadata) {

  public enum AttachmentType {
    /** Legacy libvirt virtual-network attachment (kept for backward compatibility). */
    NETWORK,
    /** Linux/OVS bridge attachment, optionally with {@code vlanTag}. */
    BRIDGE,
    /** Proxmox SDN VNet attachment (cluster-scoped bridge-like resource). */
    VNET
  }

  public ResolvedNicAttachment {
    Objects.requireNonNull(attachmentType, "attachmentType");
    if (vlanTag != null && (vlanTag < 1 || vlanTag > 4094)) {
      throw new IllegalArgumentException("vlanTag must be in range 1-4094, got: " + vlanTag);
    }
    if (model == null || model.isBlank()) {
      model = "virtio";
    }
    providerMetadata =
        providerMetadata == null || providerMetadata.isEmpty()
            ? Map.of()
            : Collections.unmodifiableMap(providerMetadata);
    if (rateLimitMbps != null && rateLimitMbps < 0) {
      throw new IllegalArgumentException("rateLimitMbps must be >= 0");
    }
    if (mtu != null && (mtu < 576 || mtu > 9000)) {
      throw new IllegalArgumentException("mtu must be in range 576-9000, got: " + mtu);
    }
  }

  /** Legacy libvirt network attachment with safe defaults. */
  public static ResolvedNicAttachment network(String networkName) {
    return new ResolvedNicAttachment(
        AttachmentType.NETWORK,
        networkName,
        null,
        null,
        "virtio",
        null,
        false,
        null,
        null,
        Map.of());
  }

  /** Bridge attachment without VLAN tag and firewall disabled (legacy default). */
  public static ResolvedNicAttachment bridge(String bridgeName) {
    return new ResolvedNicAttachment(
        AttachmentType.BRIDGE, null, bridgeName, null, "virtio", null, false, null, null, Map.of());
  }

  /** Bridge attachment with 802.1Q tag, e.g. bridge/VLAN lab mode. */
  public static ResolvedNicAttachment taggedBridge(String bridgeName, int vlanTag) {
    return new ResolvedNicAttachment(
        AttachmentType.BRIDGE,
        null,
        bridgeName,
        vlanTag,
        "virtio",
        null,
        true,
        null,
        null,
        Map.of());
  }

  /** Proxmox SDN VNet attachment. */
  public static ResolvedNicAttachment vnet(String vnetName) {
    return new ResolvedNicAttachment(
        AttachmentType.VNET, vnetName, vnetName, null, "virtio", null, true, null, null, Map.of());
  }

  /** The same card with this MTU, or unchanged when {@code mtu} is null. */
  public ResolvedNicAttachment withMtu(Integer mtu) {
    return mtu == null
        ? this
        : new ResolvedNicAttachment(
            attachmentType,
            networkName,
            bridgeName,
            vlanTag,
            model,
            macAddress,
            firewallEnabled,
            rateLimitMbps,
            mtu,
            providerMetadata);
  }

  /** Name rendered into provider config: bridge for BRIDGE, VNet/network name otherwise. */
  public String getEffectiveName() {
    return attachmentType == AttachmentType.BRIDGE ? bridgeName : networkName;
  }

  /** Alias for {@link #getEffectiveName()} matching the design's {@code attachmentName}. */
  public String attachmentName() {
    return getEffectiveName();
  }
}
