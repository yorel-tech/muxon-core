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

import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** Reads the CPUs of a Proxmox node and what can be passed through, which cost extra requests. */
public final class ProxmoxHardwareReader {

  private static final Logger log = LoggerFactory.getLogger(ProxmoxHardwareReader.class);
  private static final Pattern PCI_SLOT = Pattern.compile("hostpci\\d+");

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
   * What is passed through to a VM.
   *
   * @return empty when its configuration could not be read
   */
  public Optional<List<DeviceUse>> devicesOf(String node, String vmid) {
    try {
      JsonNode config = client.get(nodePath(node) + "/qemu/" + vmid + "/config");
      List<DeviceUse> uses = new ArrayList<>();
      for (String key : config.propertyNames()) {
        if (PCI_SLOT.matcher(key).matches()) {
          Map<String, String> values = values(config.path(key).asString(""));
          String mapping = values.get("mapping");
          uses.add(
              mapping != null
                  ? new DeviceUse(mapping, null)
                  // The first value may come without its name.
                  : new DeviceUse(null, values.getOrDefault("host", values.get(""))));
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
