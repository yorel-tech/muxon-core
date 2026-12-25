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
package com.yorel.muxon.providers.proxmox;

import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Adds and removes disks ({@code scsiN}) and network cards ({@code netN}) of a Proxmox VM. */
final class ProxmoxVmDevices {

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);

  private final ProxmoxApiClient client;

  ProxmoxVmDevices(ProxmoxApiClient client) {
    this.client = client;
  }

  static ProxmoxVmDevices connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmDevices(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /** Adds an empty disk, on the boot disk's storage when none is named. */
  void addDisk(String node, int vmid, int slot, long sizeMb, String storage) {
    String key = "scsi" + slot;
    JsonNode config = config(node, vmid);
    requireFree(config, key);
    String pool = storage;
    if (pool == null || pool.isBlank()) {
      // An adopted VM can boot from another device than scsi0.
      List<String> disks = ProxmoxVmInventory.diskDevices(config);
      String boot = disks.isEmpty() ? "" : config.path(disks.getFirst()).asString("");
      int colon = boot.indexOf(':');
      pool = colon > 0 ? boot.substring(0, colon) : "local-lvm";
    }
    String sizeGib = BigDecimal.valueOf(sizeMb).divide(BigDecimal.valueOf(1024)).toPlainString();
    apply(node, vmid, key, Map.of(key, pool + ":" + sizeGib));
  }

  /** Detaches the disk and destroys its volume. */
  void removeDisk(String node, int vmid, int slot) {
    if (slot == 0) {
      throw new IllegalArgumentException("The boot disk cannot be removed");
    }
    String key = "scsi" + slot;
    String disk = config(node, vmid).path(key).asString("");
    if (disk.isBlank()) {
      return;
    }
    apply(node, vmid, key, Map.of("delete", key));
    // Detaching leaves the volume as unusedN. Deleting that entry destroys it.
    String volume = disk.split(",", 2)[0];
    JsonNode after = config(node, vmid);
    for (String name : after.propertyNames()) {
      if (name.startsWith("unused") && volume.equals(after.path(name).asString(""))) {
        try {
          put(node, vmid, Map.of("delete", name));
        } catch (RuntimeException e) {
          // Leave the VM as it was rather than with a disk that is neither used nor gone.
          put(node, vmid, Map.of(key, disk));
          throw e;
        }
      }
    }
  }

  void addNic(String node, int vmid, int slot, String device) {
    String key = "net" + slot;
    requireFree(config(node, vmid), key);
    apply(node, vmid, key, Map.of(key, device));
  }

  /** Removes the card and the firewall rules on it, which a later card would otherwise get. */
  void removeNic(String node, int vmid, int slot) {
    String key = "net" + slot;
    if (!config(node, vmid).path(key).asString("").isBlank()) {
      apply(node, vmid, key, Map.of("delete", key));
    }
    ProxmoxFirewallAdmin firewall = new ProxmoxFirewallAdmin(client);
    List<FirewallRule> rules =
        firewall.listVmRules(node, vmid).stream()
            .filter(rule -> key.equals(rule.iface()) && rule.pos() != null)
            // Deleting a rule moves the ones after it up.
            .sorted(Comparator.comparing(FirewallRule::pos).reversed())
            .toList();
    rules.forEach(rule -> firewall.deleteVmRule(node, vmid, rule.pos()));
  }

  private static void requireFree(JsonNode config, String key) {
    if (!config.path(key).asString("").isBlank()) {
      throw new IllegalStateException("The VM already has a device " + key);
    }
  }

  /**
   * Changes the config. A running VM that cannot take a change live keeps it as pending, which
   * would apply at some later restart, so it is taken back instead.
   */
  private void apply(String node, int vmid, String key, Map<String, String> change) {
    put(node, vmid, change);
    for (JsonNode entry : client.get(vmPath(node, vmid) + "/pending")) {
      boolean pending = entry.has("pending") || entry.path("delete").asInt(0) != 0;
      if (pending && key.equals(entry.path("key").asString(""))) {
        put(node, vmid, Map.of("revert", key));
        throw new IllegalStateException(
            "The running VM cannot take this change. Stop the VM and try again.");
      }
    }
  }

  private void put(String node, int vmid, Map<String, String> params) {
    String upid = client.putForm(vmPath(node, vmid) + "/config", params).asString("");
    if (!upid.isBlank()) {
      new ProxmoxTaskPoller(client).awaitOrThrow(node, upid, TASK_TIMEOUT);
    }
  }

  private JsonNode config(String node, int vmid) {
    return client.get(vmPath(node, vmid) + "/config");
  }

  private static String vmPath(String node, int vmid) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid;
  }
}
