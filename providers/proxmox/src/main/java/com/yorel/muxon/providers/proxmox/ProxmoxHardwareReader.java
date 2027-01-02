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

import com.yorel.muxon.providers.UsbSource;
import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** Reads the CPUs of a Proxmox node and what can be passed through, which cost extra requests. */
public final class ProxmoxHardwareReader {

  private static final Logger log = LoggerFactory.getLogger(ProxmoxHardwareReader.class);
  private static final Pattern DEVICE_SLOT = Pattern.compile("(hostpci|usb)\\d+");

  private final ProxmoxApiClient client;

  ProxmoxHardwareReader(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxHardwareReader connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxHardwareReader(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials)));
  }

  /**
   * @return empty when the node does not answer or does not say
   */
  public Optional<NodeHardware> read(String node) {
    JsonNode cpu;
    try {
      cpu = client.get(nodePath(node) + "/status").path("cpuinfo");
    } catch (RuntimeException e) {
      log.warn("The CPUs of Proxmox node {} could not be read: {}", node, e.getMessage());
      return Optional.empty();
    }
    int sockets = cpu.path("sockets").asInt(0);
    String flags = cpu.path("flags").asString("").trim();
    if (sockets <= 0 && flags.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new NodeHardware(
            sockets,
            NodeHardware.vendorIn(cpu.path("model").asString("")),
            flags.isEmpty() ? null : Arrays.asList(flags.split("\\s+")),
            flags.isEmpty() ? List.of() : cpuModels(node)));
  }

  private List<String> cpuModels(String node) {
    try {
      return StreamSupport.stream(
              client.get(nodePath(node) + "/capabilities/qemu/cpu").spliterator(), false)
          .map(model -> model.path("name").asString(""))
          // Nested virtualization has its own setting.
          .filter(name -> !name.isBlank() && !name.equals("host"))
          .sorted()
          .toList();
    } catch (RuntimeException e) {
      log.warn("The CPU models of Proxmox node {} could not be read: {}", node, e.getMessage());
      return List.of();
    }
  }

  /**
   * The PCI resource mappings that the account may see, by node name. Every entry of a mapping is
   * one device.
   *
   * @return empty when Proxmox does not answer
   */
  public Optional<Map<String, List<NodeDevices>>> mappedDevices() {
    JsonNode mappings;
    try {
      mappings = client.get("/cluster/mapping/pci");
    } catch (RuntimeException e) {
      log.debug("The PCI mappings of Proxmox could not be read: {}", e.getMessage());
      return Optional.empty();
    }
    Map<String, List<NodeDevices>> devices = new HashMap<>();
    for (JsonNode mapping : mappings) {
      Map<String, List<String>> addresses = new HashMap<>();
      for (JsonNode entry : mapping.path("map")) {
        Map<String, String> values = values(entry.asString(""));
        if (values.containsKey("node") && values.containsKey("path")) {
          addresses
              .computeIfAbsent(values.get("node"), node -> new ArrayList<>())
              .add(values.get("path"));
        }
      }
      String description = mapping.path("description").asString("");
      addresses.forEach(
          (node, found) ->
              devices
                  .computeIfAbsent(node, key -> new ArrayList<>())
                  .add(
                      new NodeDevices(
                          mapping.path("id").asString(""),
                          description.isBlank() ? null : description,
                          found)));
    }
    return Optional.of(devices);
  }

  /**
   * The USB resource mappings that the account may see, by node name. Each has one device on a
   * node, or none while that is unplugged.
   *
   * @return without the nodes whose devices could not be read
   */
  public Map<String, List<NodeDevices>> mappedUsbDevices(Collection<String> nodes) {
    Map<String, List<NodeDevices>> devices = new HashMap<>();
    JsonNode mappings;
    try {
      mappings = client.get("/cluster/mapping/usb");
    } catch (RuntimeException e) {
      log.debug("The USB mappings of Proxmox could not be read: {}", e.getMessage());
      return devices;
    }
    Set<String> mapped = new HashSet<>();
    for (JsonNode mapping : mappings) {
      for (JsonNode entry : mapping.path("map")) {
        mapped.add(values(entry.asString("")).get("node"));
      }
    }
    for (String node : nodes) {
      try {
        devices.put(node, mapped.contains(node) ? usbDevices(node) : List.of());
      } catch (RuntimeException e) {
        log.warn("The USB devices of Proxmox node {} are not known: {}", node, e.getMessage());
      }
    }
    return devices;
  }

  /** Asks the node itself, because the mappings do not say whether a device is plugged in. */
  private List<NodeDevices> usbDevices(String node) {
    List<NodeDevices> devices = new ArrayList<>();
    for (JsonNode mapping :
        client.get("/cluster/mapping/usb?check-node=" + ProxmoxApiClient.encodeSegment(node))) {
      boolean missing = false;
      for (JsonNode problem : mapping.path("errors")) {
        missing |= "error".equals(problem.path("severity").asString(""));
      }
      for (JsonNode entry : mapping.path("map")) {
        Map<String, String> values = values(entry.asString(""));
        String id = values.get("id");
        if (!node.equals(values.get("node")) || id == null) {
          continue;
        }
        String path = values.get("path");
        String address =
            (path == null ? "" : path + "/") + id.toLowerCase(Locale.ROOT).replace("0x", "");
        String description = mapping.path("description").asString("");
        devices.add(
            new NodeDevices(
                UsbSource.of(mapping.path("id").asString("")),
                description.isBlank() ? null : description,
                missing ? List.of() : List.of(address)));
      }
    }
    return devices;
  }

  /**
   * What is passed through to a VM.
   *
   * @return empty when its configuration could not be read
   */
  public Optional<List<DeviceUse>> devicesOf(String node, String vmid) {
    try {
      JsonNode config = client.get(nodePath(node) + "/qemu/" + vmid + "/config");
      List<DeviceUse> uses = new ArrayList<>();
      for (String key : config.propertyNames()) {
        if (DEVICE_SLOT.matcher(key).matches()) {
          Map<String, String> values = values(config.path(key).asString(""));
          boolean usb = key.startsWith("usb");
          String mapping = values.get("mapping");
          // The first value may come without its name.
          String host = values.getOrDefault("host", values.get(""));
          if (mapping != null) {
            uses.add(new DeviceUse(usb ? UsbSource.of(mapping) : mapping, null));
          } else if (!usb) {
            uses.add(new DeviceUse(null, host));
          } else if (host != null && !host.equals("spice")) {
            uses.add(
                new DeviceUse(null, UsbSource.of(host.toLowerCase(Locale.ROOT).replace("0x", ""))));
          }
        }
      }
      return Optional.of(uses);
    } catch (RuntimeException e) {
      log.warn("The devices of VM {} on {} could not be read: {}", vmid, node, e.getMessage());
      return Optional.empty();
    }
  }

  private static String nodePath(String node) {
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node);
  }

  private static Map<String, String> values(String text) {
    Map<String, String> values = new HashMap<>();
    for (String part : text.split(",")) {
      int equals = part.indexOf('=');
      values.put(equals < 0 ? "" : part.substring(0, equals), part.substring(equals + 1));
    }
    return values;
  }
}
