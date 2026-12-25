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

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.VmInfo;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/**
 * Reads the QEMU VMs that are on a Proxmox cluster, whoever created them. It only sends GET
 * requests, so it never changes a VM.
 */
public final class ProxmoxVmInventory {

  /** Lock that Proxmox keeps on a VM suspended to disk. Every other lock means work in progress. */
  private static final String SUSPENDED = "suspended";

  private static final Pattern DISK_SLOT = Pattern.compile("(scsi|virtio|sata|ide)(\\d+)");
  private static final Pattern NIC_SLOT = Pattern.compile("net\\d+");
  private static final List<String> BUSES = List.of("scsi", "virtio", "sata", "ide");

  /** What Proxmox uses when a VM's configuration does not give a size. */
  private static final int DEFAULT_MEMORY_MB = 512;

  private final ProxmoxApiClient client;

  public ProxmoxVmInventory(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxVmInventory connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmInventory(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /**
   * A VM as the cluster lists it.
   *
   * @param lock the work Proxmox is doing on the VM, such as {@code backup}, or null
   */
  public record ListedVm(
      int vmid,
      String name,
      String node,
      VmPowerState powerState,
      int cpus,
      long memoryMb,
      String lock) {}

  /**
   * A VM with its configuration.
   *
   * @param disks data disks, the boot disk first
   * @param nicSlots the N of each netN, in order
   * @param osType {@code linux}, {@code windows}, or null when Proxmox does not say
   * @param ipAddresses from the guest agent; empty when it does not answer
   */
  public record VmDetails(
      int vmid,
      String name,
      String node,
      VmStatus status,
      VmPowerState powerState,
      int cpus,
      int memoryMb,
      List<Disk> disks,
      List<Integer> nicSlots,
      String osType,
      List<String> ipAddresses,
      String hostname,
      String lock,
      boolean template) {}

  /**
   * @param slot the N of {@code scsiN}, which is how Muxon addresses disks; for a fixed disk, a
   *     number that no scsi disk of the VM has
   * @param fixed whether a change to the disk in this slot would not reach this disk, or would
   *     treat the boot disk as a data disk
   */
  public record Disk(int slot, int sizeMb, boolean fixed) {}

  /** Every VM on the cluster except templates and containers, by VMID. */
  public List<ListedVm> list() {
    List<ListedVm> vms = new ArrayList<>();
    for (JsonNode row : client.get("/cluster/resources?type=vm")) {
      if (!"qemu".equals(row.path("type").asString("")) || row.path("template").asInt(0) == 1) {
        continue;
      }
      int vmid = row.path("vmid").asInt();
      String lock = row.path("lock").asString("");
      vms.add(
          new ListedVm(
              vmid,
              nameOf(row, vmid),
              row.path("node").asString(""),
              powerState(row.path("status").asString(""), lock),
              row.path("maxcpu").asInt(0),
              row.path("maxmem").asLong(0) / (1024 * 1024),
              workInProgress(lock)));
    }
    vms.sort(Comparator.comparingInt(ListedVm::vmid));
    return vms;
  }

  /**
   * @throws ProxmoxApiException of kind {@code NOT_FOUND} when the cluster has no such VM
   * @throws IllegalStateException when Proxmox does not know the size of one of its disks
   */
  public VmDetails read(int vmid) {
    VmInfo info = new ProxmoxVmPowerControl(client).info(vmid);
    String node = info.metadata().get("node");
    JsonNode config =
        client.get("/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid + "/config");
    GuestAgentInfo guest =
        info.powerState() == VmPowerState.ON && agentEnabled(config)
            ? new ProxmoxFirstBoot(client).query(node, vmid)
            : GuestAgentInfo.unreachable();
    return new VmDetails(
        vmid,
        nameOf(config, vmid),
        node,
        info.status(),
        info.powerState(),
        config.path("sockets").asInt(1) * config.path("cores").asInt(1),
        memoryMb(config),
        disks(config),
        config.propertyNames().stream()
            .filter(key -> NIC_SLOT.matcher(key).matches())
            .map(ProxmoxVmInventory::slotNumber)
            .sorted()
            .toList(),
        osType(config.path("ostype").asString("")),
        guest.ipAddresses() == null ? List.of() : guest.ipAddresses(),
        guest.hostname(),
        workInProgress(config.path("lock").asString("")),
        config.path("template").asInt(0) == 1);
  }

  private static String nameOf(JsonNode vm, int vmid) {
    String name = vm.path("name").asString("");
    return name.isBlank() ? "vm-" + vmid : name;
  }

  private static String workInProgress(String lock) {
    return lock.isBlank() || SUSPENDED.equals(lock) ? null : lock;
  }

  private static VmPowerState powerState(String status, String lock) {
    return switch (status) {
      case "running" -> VmPowerState.ON;
      case "stopped" -> SUSPENDED.equals(lock) ? VmPowerState.SUSPENDED : VmPowerState.OFF;
      default -> VmPowerState.UNKNOWN;
    };
  }

  /** The value is {@code 1} or a list such as {@code enabled=1,fstrim_cloned_disks=1}. */
  private static boolean agentEnabled(JsonNode config) {
    String first = config.path("agent").asString("").split(",")[0];
    return "1".equals(first) || "enabled=1".equals(first);
  }

  /** The value is a number, or {@code current=2048} in newer versions. */
  private static int memoryMb(JsonNode config) {
    String memory = config.path("memory").asString("").split(",")[0].replace("current=", "");
    return memory.isBlank() ? DEFAULT_MEMORY_MB : Integer.parseInt(memory.trim());
  }

  private static List<Disk> disks(JsonNode config) {
    List<String> devices = diskDevices(config);
    Set<Integer> taken =
        devices.stream()
            .filter(ProxmoxVmInventory::isScsi)
            .map(ProxmoxVmInventory::slotNumber)
            .collect(Collectors.toCollection(HashSet::new));
    List<Disk> disks = new ArrayList<>();
    for (String device : devices) {
      int slot = isScsi(device) ? slotNumber(device) : lowestFree(taken);
      taken.add(slot);
      boolean boots = device.equals(devices.getFirst());
      disks.add(
          new Disk(
              slot,
              sizeMb(device, config.path(device).asString("")),
              !isScsi(device) || (boots && slot != 0)));
    }
    return disks;
  }

  private static boolean isScsi(String device) {
    return device.startsWith("scsi");
  }

  private static int lowestFree(Set<Integer> taken) {
    int slot = 0;
    while (taken.contains(slot)) {
      slot++;
    }
    return slot;
  }

  /** The devices that hold data disks, such as {@code scsi0}, the boot disk first. */
  static List<String> diskDevices(JsonNode config) {
    List<String> slots =
        new ArrayList<>(
            config.propertyNames().stream()
                .filter(key -> DISK_SLOT.matcher(key).matches())
                .filter(key -> isDisk(config.path(key).asString("")))
                .sorted(
                    Comparator.comparingInt(ProxmoxVmInventory::busOrder)
                        .thenComparingInt(ProxmoxVmInventory::slotNumber))
                .toList());
    bootSlots(config).stream()
        .filter(slots::contains)
        .findFirst()
        .ifPresent(
            boot -> {
              slots.remove(boot);
              slots.addFirst(boot);
            });
    return slots;
  }

  private static boolean isDisk(String value) {
    return !value.contains("media=cdrom") && !value.startsWith("none");
  }

  private static int busOrder(String slot) {
    Matcher matcher = DISK_SLOT.matcher(slot);
    return matcher.matches() ? BUSES.indexOf(matcher.group(1)) : BUSES.size();
  }

  private static int slotNumber(String slot) {
    return Integer.parseInt(slot.replaceAll("\\D", ""));
  }

  /** Boot devices in order: {@code order=scsi0;net0}, or {@code bootdisk} in older VMs. */
  private static List<String> bootSlots(JsonNode config) {
    String boot = config.path("boot").asString("");
    return boot.startsWith("order=")
        ? Arrays.asList(boot.substring("order=".length()).split(";"))
        : List.of(config.path("bootdisk").asString(""));
  }

  private static int sizeMb(String slot, String value) {
    BigDecimal size;
    try {
      size = ProxmoxDiskResizer.sizeMb(value);
    } catch (IllegalStateException e) {
      throw new IllegalStateException(
          "Proxmox does not know the size of disk "
              + slot
              + ". Run 'qm disk rescan' on the VM's node and try again.",
          e);
    }
    return size.setScale(0, RoundingMode.CEILING).intValueExact();
  }

  private static String osType(String proxmoxType) {
    String type = proxmoxType.toLowerCase(Locale.ROOT);
    if (type.matches("l2\\d")) {
      return "linux";
    }
    return type.startsWith("w") ? "windows" : null;
  }
}
