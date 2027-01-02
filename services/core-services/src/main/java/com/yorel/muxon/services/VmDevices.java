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
package com.yorel.muxon.services;

import com.yorel.muxon.api.model.DeviceState;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NetworkSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** The disks and network cards recorded in a VM's spec, addressed by slot. */
public final class VmDevices {

  public static final String DISK = "disk";
  public static final String NIC = "nic";

  /** A device of the server. These have rows of their own, and the spec only counts them. */
  public static final String DEVICE = "device";

  /** As many as Proxmox numbers: net0 to net31. */
  public static final int MAX_NICS = 32;

  private VmDevices() {}

  static List<DiskSpec> disks(VmSpec spec) {
    if (spec.getStorage() == null) {
      spec.setStorage(new StorageSpec());
    }
    if (spec.getStorage().getDisks() == null) {
      spec.getStorage().setDisks(new ArrayList<>());
    }
    return spec.getStorage().getDisks();
  }

  static List<NicSpec> nics(VmSpec spec) {
    if (spec.getNetwork() == null) {
      spec.setNetwork(new NetworkSpec());
    }
    if (spec.getNetwork().getNics() == null) {
      spec.getNetwork().setNics(new ArrayList<>());
    }
    return spec.getNetwork().getNics();
  }

  /**
   * Writes every device's slot into the spec. A device without one sits in the slot of its
   * position, which is only true until a device before it is removed.
   */
  static void stampSlots(VmSpec spec) {
    List<DiskSpec> disks = disks(spec);
    for (int i = 0; i < disks.size(); i++) {
      if (disks.get(i).getSlot() == null) {
        disks.get(i).setSlot(i);
      }
    }
    List<NicSpec> nics = nics(spec);
    for (int i = 0; i < nics.size(); i++) {
      if (nics.get(i).getSlot() == null) {
        nics.get(i).setSlot(i);
      }
    }
  }

  static final String FIXED_DISK =
      "Muxon cannot change this disk, because of how it was attached before the VM was adopted."
          + " Ask a system administrator to change it on the hypervisor.";

  /** Drops the values that only the server sets from a create request. */
  static void clearServerFields(VmSpec spec) {
    if (spec == null) {
      return;
    }
    if (spec.getStorage() != null && spec.getStorage().getDisks() != null) {
      spec.getStorage()
          .getDisks()
          .forEach(
              disk -> {
                disk.setSlot(null);
                disk.setFixed(null);
                disk.setState(null);
              });
    }
    if (spec.getNetwork() != null && spec.getNetwork().getNics() != null) {
      spec.getNetwork()
          .getNics()
          .forEach(
              nic -> {
                nic.setSlot(null);
                nic.setState(null);
                nic.setMacAddress(null);
              });
    }
  }

  static boolean changeInProgress(VmSpec spec, String exceptKind, Integer exceptSlot) {
    return disks(spec).stream()
            .anyMatch(
                d ->
                    d.getState() != null
                        && !(DISK.equals(exceptKind) && Objects.equals(d.getSlot(), exceptSlot)))
        || nics(spec).stream()
            .anyMatch(
                n ->
                    n.getState() != null
                        && !(NIC.equals(exceptKind) && Objects.equals(n.getSlot(), exceptSlot)));
  }

  /** The lowest slot from {@code first} that no device in {@code taken} occupies. */
  static int freeSlot(List<Integer> taken, int first, int max) {
    for (int slot = first; slot < max; slot++) {
      if (!taken.contains(slot)) {
        return slot;
      }
    }
    throw new IllegalStateException("The VM cannot have more than " + max + " of these devices");
  }

  /** Ends a change: the device in {@code slot} either stays, without a state, or is dropped. */
  public static void finish(VmSpec spec, String kind, int slot, boolean keep) {
    if (DEVICE.equals(kind)) {
      throw new IllegalArgumentException("The spec does not have the slots of devices");
    }
    if (DISK.equals(kind)) {
      if (keep) {
        disks(spec).stream()
            .filter(d -> Objects.equals(d.getSlot(), slot))
            .forEach(d -> d.setState(null));
      } else {
        disks(spec).removeIf(d -> Objects.equals(d.getSlot(), slot));
      }
    } else if (keep) {
      nics(spec).stream()
          .filter(n -> Objects.equals(n.getSlot(), slot))
          .forEach(n -> n.setState((DeviceState) null));
    } else {
      nics(spec).removeIf(n -> Objects.equals(n.getSlot(), slot));
      if (!nics(spec).isEmpty() && nics(spec).stream().noneMatch(n -> isPrimary(n))) {
        nics(spec).getFirst().setIsPrimary(true);
      }
    }
  }

  private static boolean isPrimary(NicSpec nic) {
    return Boolean.TRUE.equals(nic.getIsPrimary());
  }

  /** The subnet of the first network card that has one, or null. */
  public static UUID firstSubnet(VmSpec spec) {
    return nics(spec).stream()
        .map(NicSpec::getSubnetId)
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }
}
