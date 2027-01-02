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
package com.yorel.muxon.providers.usage;

import com.yorel.muxon.providers.UsbSource;
import java.util.Arrays;
import java.util.List;

/**
 * The devices of one kind on a node, which can be passed through to VMs.
 *
 * @param source what the hypervisor calls the kind: a resource mapping on Proxmox, or {@code
 *     vendor:product} on libvirt. See {@link UsbSource} for USB
 * @param description for a person who chooses among them, or null
 * @param addresses one for each device that is there: the PCI address, and for USB the bus and
 *     port, which Proxmox mappings have with the vendor and product after a slash
 * @param taken how many of them guests use that Muxon did not give a device
 * @param takenAddresses which ones these are, where the hypervisor says so
 */
public record NodeDevices(
    String source,
    String description,
    List<String> addresses,
    int taken,
    List<String> takenAddresses) {

  public NodeDevices {
    addresses = addresses == null ? List.of() : List.copyOf(addresses);
    takenAddresses = takenAddresses == null ? List.of() : List.copyOf(takenAddresses);
  }

  public NodeDevices(String source, String description, List<String> addresses) {
    this(source, description, addresses, 0, List.of());
  }

  public NodeDevices withTaken(int count, List<String> which) {
    return new NodeDevices(source, description, addresses, count, which);
  }

  /** Whether a guest that names this device or kind in its configuration uses one of these. */
  public boolean isUsedBy(DeviceUse use) {
    return use.source() != null ? source.equals(use.source()) : addressOf(use) != null;
  }

  /** The address of the device in use, or null when it is not one of these or not known. */
  public String addressOf(DeviceUse use) {
    if (use.address() == null) {
      return null;
    }
    if (UsbSource.isUsb(source) || UsbSource.isUsb(use.address())) {
      return UsbSource.isUsb(source) && UsbSource.isUsb(use.address())
          ? usbAddressOf(UsbSource.name(use.address()))
          : null;
    }
    String used = full(use.address());
    return addresses.stream()
        .filter(address -> full(address).startsWith(used) || used.startsWith(full(address)))
        .findFirst()
        .orElse(null);
  }

  private String usbAddressOf(String used) {
    return addresses.stream()
        .filter(address -> Arrays.asList(address.split("/")).contains(used))
        .findFirst()
        .orElse(null);
  }

  /** With the PCI domain, which is left out where it is 0. */
  private static String full(String address) {
    return address.indexOf(':') == address.lastIndexOf(':') ? "0000:" + address : address;
  }
}
