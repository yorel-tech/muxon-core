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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** The entries {@code hostpciN} and {@code usbN} in the configuration of a VM. */
final class ProxmoxPassthrough {

  private static final Pattern KEY = Pattern.compile("(hostpci|usb)\\d+");

  private static final int MAX_PCI = 16;
  private static final int MAX_USB = 14;

  private ProxmoxPassthrough() {}

  static String key(AttachedDevice device, int number) {
    return prefix(device) + number;
  }

  private static String prefix(AttachedDevice device) {
    return device.isUsb() ? "usb" : "hostpci";
  }

  /** By mapping, because Proxmox lets only root name an address. */
  static String value(AttachedDevice device, boolean pciExpress) {
    return "mapping=" + device.sourceName() + (pciExpress && !device.isUsb() ? ",pcie=1" : "");
  }

  /** The devices in a configuration, without USB redirection, which takes nothing of the server. */
  static Map<String, String> in(JsonNode config) {
    Map<String, String> devices = new LinkedHashMap<>();
    for (String key : config.propertyNames()) {
      String value = config.path(key).asString("");
      if (KEY.matcher(key).matches() && !value.contains("spice")) {
        devices.put(key, value);
      }
    }
    return devices;
  }

  static Map<String, String> in(Map<String, String> config) {
    Map<String, String> devices = new LinkedHashMap<>(config);
    devices.keySet().removeIf(key -> !KEY.matcher(key).matches());
    return devices;
  }

  /** Guests can fail to see a device after a gap, so the lowest free number comes first. */
  static int freeNumber(JsonNode config, AttachedDevice device) {
    int max = device.isUsb() ? MAX_USB : MAX_PCI;
    for (int number = 0; number < max; number++) {
      if (!config.hasNonNull(key(device, number))) {
        return number;
      }
    }
    throw new IllegalStateException(
        "The VM has " + max + (device.isUsb() ? " USB" : " PCI") + " devices, which is the most");
  }

  /**
   * Where the VM has this device, or null when it no longer has it. A mapping of a PCI device can
   * be there several times, so its number comes first.
   */
  static String find(JsonNode config, AttachedDevice device) {
    Map<String, String> devices = in(config);
    if (device.number() != null) {
      String expected = key(device, device.number());
      if (names(devices.get(expected), device)) {
        return expected;
      }
    }
    return devices.entrySet().stream()
        .filter(entry -> entry.getKey().startsWith(prefix(device)))
        .filter(entry -> device.isUsb() && names(entry.getValue(), device))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  static boolean names(String value, AttachedDevice device) {
    List<String> parts = value == null ? List.of() : Arrays.asList(value.split(","));
    return parts.contains("mapping=" + device.sourceName());
  }

  /** What to send so that a VM with {@code config} has exactly the devices {@code wanted}. */
  static void restore(
      JsonNode config,
      Map<String, String> wanted,
      Map<String, String> changes,
      List<String> remove) {
    Map<String, String> now = in(config);
    now.keySet().stream().filter(key -> !wanted.containsKey(key)).forEach(remove::add);
    wanted.forEach(
        (key, value) -> {
          if (!value.equals(now.get(key))) {
            changes.put(key, value);
          }
        });
  }
}
