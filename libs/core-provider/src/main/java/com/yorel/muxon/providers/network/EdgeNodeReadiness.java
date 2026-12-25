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
package com.yorel.muxon.providers.network;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Parses {@code network_edge_node.capabilities} and decides whether the appliance may be ACTIVE.
 *
 * <p>Required fields are provider VM id, provider node, agent certificate identity, public bridge,
 * attachment mode, NIC and subnet capacity, and the management endpoint. Malformed documents and
 * unreachable agents are not ready.
 */
public final class EdgeNodeReadiness {

  public static final Set<String> ATTACHMENT_MODES = Set.of("SDN_VNET", "VLAN_TRUNK", "TAGGED_NIC");

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private EdgeNodeReadiness() {}

  public record Assessment(boolean ready, List<String> errors) {

    public Assessment {
      errors = errors == null ? List.of() : List.copyOf(errors);
    }
  }

  public static Assessment evaluate(String capabilitiesJson, EdgeHealthProbe probe) {
    List<String> errors = new ArrayList<>();
    if (capabilitiesJson == null || capabilitiesJson.isBlank()) {
      return new Assessment(false, List.of("edge capabilities are required"));
    }
    JsonNode root;
    try {
      root = MAPPER.readTree(capabilitiesJson);
    } catch (RuntimeException e) {
      return new Assessment(false, List.of("edge capabilities are not valid JSON"));
    }
    if (!root.isObject()) {
      return new Assessment(false, List.of("edge capabilities must be a JSON object"));
    }
    String providerVmId = text(root, "providerVmId", errors);
    text(root, "providerNode", errors);
    String agentIdentity = text(root, "agentIdentity", errors);
    text(root, "publicBridge", errors);
    String mode = text(root, "attachmentMode", errors);
    if (mode != null && !ATTACHMENT_MODES.contains(mode)) {
      errors.add("attachmentMode must be SDN_VNET, VLAN_TRUNK, or TAGGED_NIC");
    }
    positive(root, "maxNics", errors);
    positive(root, "maxSubnets", errors);
    String endpoint = text(root, "managementEndpoint", errors);
    if (endpoint != null && !validEndpoint(endpoint)) {
      errors.add("managementEndpoint must be host:port");
    }
    EdgeNodeCapabilities uplink = EdgeNodeCapabilities.parse(capabilitiesJson);
    if (!"ON_LINK".equals(uplink.advertisementMode())
        && !"STATIC_ROUTE".equals(uplink.advertisementMode())) {
      errors.add("advertisementMode must be ON_LINK or STATIC_ROUTE");
    } else if ("STATIC_ROUTE".equals(uplink.advertisementMode())
        && uplink.upstreamNextHop() == null) {
      errors.add("STATIC_ROUTE requires upstreamNextHop");
    }
    String onLink = uplink.upstreamOnLinkCidr();
    if (onLink != null && (!Ipv4.isCidr(onLink) || onLink.endsWith("/0"))) {
      errors.add("upstreamOnLinkCidr must be an IPv4 network, for example 203.0.113.0/24");
    } else if (onLink != null
        && uplink.upstreamNextHop() != null
        && !Ipv4.contains(onLink, uplink.upstreamNextHop())) {
      errors.add("upstreamOnLinkCidr must contain upstreamNextHop");
    }
    if (!errors.isEmpty()) {
      return new Assessment(false, errors);
    }
    boolean reachable = false;
    try {
      reachable = probe != null && probe.reachable(endpoint, agentIdentity);
    } catch (RuntimeException e) {
      reachable = false;
    }
    if (!reachable) {
      errors.add("edge agent is unreachable at " + endpoint + " for vm " + providerVmId);
    }
    return new Assessment(errors.isEmpty(), errors);
  }

  private static String text(JsonNode root, String field, List<String> errors) {
    JsonNode node = root.get(field);
    if (node == null || !node.isString() || node.stringValue().isBlank()) {
      errors.add(field + " is required");
      return null;
    }
    return node.stringValue();
  }

  private static void positive(JsonNode root, String field, List<String> errors) {
    JsonNode node = root.get(field);
    if (node == null || !node.isNumber() || node.asInt() < 1) {
      errors.add(field + " must be an integer >= 1");
    }
  }

  private static boolean validEndpoint(String endpoint) {
    String portText;
    if (endpoint.startsWith("[")) {
      int end = endpoint.indexOf("]:");
      if (end < 2) {
        return false;
      }
      portText = endpoint.substring(end + 2);
    } else {
      int colon = endpoint.lastIndexOf(':');
      if (colon <= 0) {
        return false;
      }
      portText = endpoint.substring(colon + 1);
    }
    try {
      int port = Integer.parseInt(portText);
      return port >= 1 && port <= 65535;
    } catch (NumberFormatException e) {
      return false;
    }
  }
}
