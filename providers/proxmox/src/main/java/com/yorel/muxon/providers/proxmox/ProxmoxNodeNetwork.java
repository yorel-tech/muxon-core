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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * A single row of {@code GET /nodes/{node}/network}: one Linux interface (physical NIC, bond,
 * bridge, or VLAN device) with the fields the fabric validator and SDN planner need.
 */
public record ProxmoxNodeNetwork(
    String iface,
    String type,
    boolean active,
    List<String> bridgePorts,
    boolean vlanAware,
    List<String> slaves,
    String address,
    String netmask,
    Integer mtu) {

  public ProxmoxNodeNetwork {
    bridgePorts = bridgePorts == null ? List.of() : List.copyOf(bridgePorts);
    slaves = slaves == null ? List.of() : List.copyOf(slaves);
  }

  /** Parses one network row; unknown extra fields are ignored for forward compatibility. */
  public static ProxmoxNodeNetwork fromJson(JsonNode node) {
    return new ProxmoxNodeNetwork(
        node.path("iface").asText(null),
        node.path("type").asText(null),
        node.path("active").asInt(0) == 1,
        splitPorts(node.path("bridge_ports").asText(null)),
        node.path("bridge_vlan_aware").asInt(0) == 1,
        splitPorts(node.path("slaves").asText(null)),
        blankToNull(node.path("address").asText(null)),
        blankToNull(node.path("netmask").asText(null)),
        node.hasNonNull("mtu") ? node.path("mtu").asInt() : null);
  }

  public boolean isBridge() {
    return "bridge".equalsIgnoreCase(type);
  }

  public boolean isPhysical() {
    return "eth".equalsIgnoreCase(type);
  }

  public boolean isBond() {
    return "bond".equalsIgnoreCase(type);
  }

  private static List<String> splitPorts(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<String> ports = new ArrayList<>();
    for (String part : raw.trim().split("\\s+")) {
      if (!part.isBlank()) {
        ports.add(part);
      }
    }
    return Collections.unmodifiableList(ports);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
