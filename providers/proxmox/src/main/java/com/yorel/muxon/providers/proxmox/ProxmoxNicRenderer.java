/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

package com.yorel.muxon.providers.proxmox;

import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.ResolvedNicAttachment.AttachmentType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Renders a resolved NIC as a Proxmox QEMU {@code netN} value.
 *
 * <p>Subnet-backed attachments never fall back to {@code vmbr0}. That bridge is emitted only for
 * an explicit legacy NIC that has no subnet.
 */
public final class ProxmoxNicRenderer {

  public static final String LEGACY_DEVICE = "virtio,bridge=vmbr0";
  public static final String LEGACY_FLAG = "legacyVmbr0Nic";

  private ProxmoxNicRenderer() {}

  /** True unless provider metadata sets {@code legacyVmbr0Nic} to false. */
  public static boolean legacyEnabled(Map<String, ?> metadata) {
    if (metadata == null || !metadata.containsKey(LEGACY_FLAG)) {
      return true;
    }
    return !"false".equalsIgnoreCase(String.valueOf(metadata.get(LEGACY_FLAG)));
  }

  /** One {@code netN} device string. Order of keys matches the Proxmox QEMU config. */
  public static String render(ResolvedNicAttachment nic) {
    if (nic == null) {
      throw new IllegalArgumentException("NIC attachment is required");
    }
    String bridge =
        nic.attachmentType() == AttachmentType.BRIDGE ? nic.bridgeName() : nic.networkName();
    if (bridge == null || bridge.isBlank()) {
      throw new IllegalArgumentException("NIC attachment has no bridge or VNet name");
    }
    String model = nic.model() == null || nic.model().isBlank() ? "virtio" : nic.model();
    StringBuilder device = new StringBuilder(model);
    if (nic.macAddress() != null && !nic.macAddress().isBlank()) {
      device.append('=').append(nic.macAddress());
    }
    device.append(",bridge=").append(bridge);
    if (nic.vlanTag() != null) {
      device.append(",tag=").append(nic.vlanTag());
    }
    if (nic.firewallEnabled()) {
      device.append(",firewall=1");
    }
    if (nic.rateLimitMbps() != null) {
      device.append(",rate=").append(nic.rateLimitMbps());
    }
    if (nic.mtu() != null) {
      device.append(",mtu=").append(nic.mtu());
    }
    return device.toString();
  }

  /** {@code net0}, {@code net1}, ... in attachment order. */
  public static List<String> renderAll(List<ResolvedNicAttachment> nics) {
    List<String> devices = new ArrayList<>();
    if (nics == null) {
      return devices;
    }
    for (ResolvedNicAttachment nic : nics) {
      devices.add(render(nic));
    }
    return List.copyOf(devices);
  }
}
