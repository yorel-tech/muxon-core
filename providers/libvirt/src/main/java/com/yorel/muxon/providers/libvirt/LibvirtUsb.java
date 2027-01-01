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
package com.yorel.muxon.providers.libvirt;

import com.yorel.muxon.providers.AttachedDevice;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Element;

/**
 * A USB device that is plugged in to a libvirt host.
 *
 * @param device its number on the bus, which changes when it is plugged in again
 * @param port bus and port, such as {@code 1-2.4}, which do not change
 * @param id {@code vendor:product}
 */
record LibvirtUsb(int bus, int device, String port, String id, String description) {

  /** The first version that finds a device by its port. Older ones only know its number. */
  static final long NAMES_PORTS = 12_001_000;

  private static final Pattern PORT = Pattern.compile("(\\d+)-(\\d+(?:\\.\\d+)*)");
  private static final Pattern ID = Pattern.compile("([0-9a-f]{4}):([0-9a-f]{4})");

  /**
   * @param description what libvirt says about a device of the host
   * @return null for the controllers of the host itself
   */
  static LibvirtUsb read(String description) {
    Element device = LibvirtHardware.parse(description);
    Element usb = LibvirtHardware.child(device, "capability");
    Element vendor = LibvirtHardware.child(usb, "vendor");
    Element product = LibvirtHardware.child(usb, "product");
    String path = LibvirtHardware.text(LibvirtHardware.child(device, "path"));
    String port = path.substring(path.lastIndexOf('/') + 1);
    if (vendor == null || product == null || !PORT.matcher(port).matches()) {
      return null;
    }
    return new LibvirtUsb(
        LibvirtHardware.number(LibvirtHardware.text(LibvirtHardware.child(usb, "bus"))),
        LibvirtHardware.number(LibvirtHardware.text(LibvirtHardware.child(usb, "device"))),
        port,
        LibvirtHardware.hex(vendor.getAttribute("id"))
            + ":"
            + LibvirtHardware.hex(product.getAttribute("id")),
        (LibvirtHardware.text(vendor) + " " + LibvirtHardware.text(product)).trim());
  }

  /**
   * The element for the configuration of a VM.
   *
   * @param plugged the USB devices of the host
   * @param libvirtVersion of the host, as libvirt writes it
   * @throws IllegalStateException when the device is not there, or this libvirt could take another
   */
  static String xml(AttachedDevice device, List<LibvirtUsb> plugged, long libvirtVersion) {
    Matcher port = PORT.matcher(device.address() == null ? "" : device.address());
    Matcher id = ID.matcher(device.sourceName());
    if (!port.matches() || !id.matches()) {
      throw new IllegalArgumentException("Not a USB device: " + device);
    }
    List<LibvirtUsb> same =
        plugged.stream().filter(found -> found.id().equals(device.sourceName())).toList();
    if (same.stream().noneMatch(found -> found.port().equals(device.address()))) {
      throw new IllegalStateException(
          "The device of the type " + device.typeName() + " is not plugged in to the server");
    }
    boolean namesPort = libvirtVersion >= NAMES_PORTS;
    if (!namesPort && same.size() > 1) {
      throw new IllegalStateException(
          "The server has several identical USB devices of the type "
              + device.typeName()
              + ". Only libvirt 12.1 or later can tell them apart.");
    }
    return "<hostdev mode='subsystem' type='usb' managed='yes'><source><vendor id='0x"
        + id.group(1)
        + "'/><product id='0x"
        + id.group(2)
        + "'/>"
        + (namesPort ? "<address bus='" + port.group(1) + "' port='" + port.group(2) + "'/>" : "")
        + "</source></hostdev>";
  }
}
