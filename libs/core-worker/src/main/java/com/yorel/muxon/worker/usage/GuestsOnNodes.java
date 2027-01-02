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
package com.yorel.muxon.worker.usage;

import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore.ManagedVm;
import com.yorel.muxon.providers.proxmox.ProxmoxVmProvider;
import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Tells the guests on the nodes of a provider apart: those that Muxon manages, and the others. */
final class GuestsOnNodes {

  private final Map<String, ManagedVm> managed = new HashMap<>();
  private final Set<String> namesBeingCreated = new HashSet<>();

  GuestsOnNodes(List<ManagedVm> vms) {
    for (ManagedVm vm : vms) {
      if (vm.externalId() != null) {
        managed.put(vm.externalId(), vm);
      } else {
        // What the drivers call a VM on Proxmox and on libvirt.
        namesBeingCreated.add(ProxmoxVmProvider.proxmoxName(vm.name(), vm.id()));
        namesBeingCreated.add("vm-" + vm.id());
      }
    }
  }

  /** The VM of Muxon that this guest is, or null. */
  ManagedVm managed(Guest guest) {
    return managed.get(guest.id());
  }

  private boolean isBeingCreated(Guest guest) {
    return managed(guest) == null && namesBeingCreated.contains(guest.name());
  }

  /** Whether the guest can have a device that Muxon did not give it. */
  boolean mayHaveOwnDevices(Guest guest) {
    ManagedVm vm = managed(guest);
    return vm == null ? !isBeingCreated(guest) : vm.adopted();
  }

  /** Stores on the node how much its unmanaged guests take. */
  void count(NodeEntity node, NodeUsage reading) {
    if (reading.guests() == null) {
      return;
    }
    List<Guest> others =
        reading.guests().stream()
            .filter(guest -> managed(guest) == null && !isBeingCreated(guest))
            .toList();
    node.setOtherGuests(others.size());
    node.setOtherVcpus(others.stream().mapToInt(Guest::cpus).sum());
    node.setOtherMemoryMb(others.stream().mapToLong(Guest::memoryMb).sum());
  }

  /** The devices with what other guests use. Where that was not read, the last count stays. */
  List<NodeDevices> withUse(NodeEntity node, NodeUsage reading) {
    List<Guest> users =
        reading.guests() == null
            ? null
            : reading.guests().stream().filter(this::mayHaveOwnDevices).toList();
    boolean known = users != null && users.stream().noneMatch(guest -> guest.devices() == null);
    return reading.devices().stream()
        .map(devices -> known ? used(devices, users) : lastKnown(node, devices))
        .toList();
  }

  private NodeDevices used(NodeDevices devices, List<Guest> users) {
    var uses = users.stream().flatMap(guest -> ownUses(devices, guest).stream()).toList();
    return devices.withTaken(
        uses.size(), uses.stream().map(devices::addressOf).filter(Objects::nonNull).toList());
  }

  /** The uses of a guest without those of the devices that Muxon gave it. */
  private List<DeviceUse> ownUses(NodeDevices devices, Guest guest) {
    List<DeviceUse> uses =
        new ArrayList<>(guest.devices().stream().filter(devices::isUsedBy).toList());
    ManagedVm vm = managed(guest);
    for (HeldDevice held : vm == null ? List.<HeldDevice>of() : vm.devices()) {
      if (devices.source().equals(held.source())) {
        uses.stream()
            .filter(use -> held.address() == null || held.address().equals(devices.addressOf(use)))
            .findFirst()
            .ifPresent(uses::remove);
      }
    }
    return uses;
  }

  private static NodeDevices lastKnown(NodeEntity node, NodeDevices devices) {
    return node.getDevices() == null
        ? devices
        : node.getDevices().stream()
            .filter(before -> before.source().equals(devices.source()))
            .findFirst()
            .map(before -> devices.withTaken(before.taken(), before.takenAddresses()))
            .orElse(devices);
  }
}
