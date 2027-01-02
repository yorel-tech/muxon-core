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

import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Adds and removes disks, network cards and passed-through devices of a Proxmox VM. */
final class ProxmoxVmDevices {

  private static final Duration TASK_TIMEOUT = Duration.ofMinutes(5);

  private static final String ADDING = "addingDevice";
  private static final String REMOVING = "removingDisk";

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
    awaitEarlierTask();
    JsonNode config = config(node, vmid);
    if (added(config, key)) {
      requireLive(node, vmid, key);
      return;
    }
    String pool = storage;
    if (pool == null || pool.isBlank()) {
      // An adopted VM can boot from another device than scsi0.
      List<String> disks = ProxmoxVmInventory.diskDevices(config);
      String boot = disks.isEmpty() ? "" : config.path(disks.getFirst()).asString("");
      int colon = boot.indexOf(':');
      pool = colon > 0 ? boot.substring(0, colon) : "local-lvm";
    }
    String sizeGib = BigDecimal.valueOf(sizeMb).divide(BigDecimal.valueOf(1024)).toPlainString();
    checkpoint().put(Map.of(ADDING, key));
    apply(node, vmid, key, Map.of(key, pool + ":" + sizeGib));
  }

  /** Detaches the disk and destroys its volume. */
  void removeDisk(String node, int vmid, int slot) {
    if (slot == 0) {
      throw new IllegalArgumentException("The boot disk cannot be removed");
    }
    String key = "scsi" + slot;
    awaitEarlierTask();
    String disk = config(node, vmid).path(key).asString("");
    if (!disk.isBlank()) {
      checkpoint().put(Map.of(REMOVING, disk));
      apply(node, vmid, key, Map.of("delete", key));
    } else if (checkpoint().state().get(REMOVING) instanceof String detached) {
      disk = detached;
    } else {
      return;
    }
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
    awaitEarlierTask();
    if (added(config(node, vmid), key)) {
      requireLive(node, vmid, key);
      return;
    }
    checkpoint().put(Map.of(ADDING, key));
    apply(node, vmid, key, Map.of(key, device));
  }

  /** Removes the card and the firewall rules on it, which a later card would otherwise get. */
  void removeNic(String node, int vmid, int slot) {
    String key = "net" + slot;
    awaitEarlierTask();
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

  /**
   * @return the number that the device got
   */
  int addDevice(String node, int vmid, AttachedDevice device) {
    awaitEarlierTask();
    JsonNode config = config(node, vmid);
    if (checkpoint().state().get(ADDING) instanceof String earlier
        && ProxmoxPassthrough.names(config.path(earlier).asString(""), device)) {
      requireLive(node, vmid, earlier);
      return Integer.parseInt(earlier.replaceFirst("\\D+", ""));
    }
    int number = ProxmoxPassthrough.freeNumber(config, device);
    String key = ProxmoxPassthrough.key(device, number);
    // The machine type of a VM never changes, because its guest would see other hardware.
    boolean pciExpress = config.path("machine").asString("").contains("q35");
    checkpoint().put(Map.of(ADDING, key));
    apply(node, vmid, key, Map.of(key, ProxmoxPassthrough.value(device, pciExpress)));
    return number;
  }

  void removeDevice(String node, int vmid, AttachedDevice device) {
    awaitEarlierTask();
    String key = ProxmoxPassthrough.find(config(node, vmid), device);
    if (key != null) {
      apply(node, vmid, key, Map.of("delete", key));
    }
  }

  /** Whether an earlier attempt at this command has added the device. Fails if anyone else has. */
  private static boolean added(JsonNode config, String key) {
    if (config.path(key).asString("").isBlank()) {
      return false;
    }
    if (!key.equals(checkpoint().state().get(ADDING))) {
      throw new IllegalStateException("The VM already has a device " + key);
    }
    return true;
  }

  private static CommandCheckpoint checkpoint() {
    return CommandCheckpoint.current();
  }

  private void awaitEarlierTask() {
    new ProxmoxTaskPoller(client).awaitEarlier(TASK_TIMEOUT);
  }

  /**
   * Changes the config. A running VM that cannot take a change live keeps it as pending, which
   * would apply at some later restart, so it is taken back instead.
   */
  private void apply(String node, int vmid, String key, Map<String, String> change) {
    put(node, vmid, change);
    requireLive(node, vmid, key);
  }

  private void requireLive(String node, int vmid, String key) {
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
