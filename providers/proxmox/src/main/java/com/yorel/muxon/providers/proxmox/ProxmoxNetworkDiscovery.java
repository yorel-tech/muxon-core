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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Read-only Proxmox network discovery for fabric validation.
 *
 * <p>Lists node interfaces and SDN zones/VNets so higher layers can refuse to reference bridges,
 * bonds, or VLANs that do not exist on the target node instead of failing mid-provision.
 */
public final class ProxmoxNetworkDiscovery {

  private final ProxmoxApiClient client;

  public ProxmoxNetworkDiscovery(ProxmoxApiClient client) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    this.client = client;
  }

  /** Returns every interface row reported by {@code GET /nodes/{node}/network}. */
  public List<ProxmoxNodeNetwork> listNodeNetworks(String node) {
    requireNode(node);
    JsonNode data = client.get("/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/network");
    List<ProxmoxNodeNetwork> networks = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(row -> networks.add(ProxmoxNodeNetwork.fromJson(row)));
    }
    return List.copyOf(networks);
  }

  /** Returns the cluster members from {@code GET /nodes} with online status. */
  public List<ProxmoxClusterState.ClusterNode> listClusterNodes() {
    JsonNode data = client.get("/nodes");
    List<ProxmoxClusterState.ClusterNode> nodes = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(
          row -> {
            String name = row.path("node").asText(null);
            if (name != null && !name.isBlank()) {
              nodes.add(
                  new ProxmoxClusterState.ClusterNode(
                      name, "online".equalsIgnoreCase(row.path("status").asText())));
            }
          });
    }
    return List.copyOf(nodes);
  }

  /** Returns the names of all configured SDN zones ({@code GET /cluster/sdn/zones}). */
  public List<String> listSdnZones() {
    JsonNode data = client.get("/cluster/sdn/zones");
    List<String> zones = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(
          row -> {
            String zone = row.path("zone").asText(null);
            if (zone != null && !zone.isBlank()) {
              zones.add(zone);
            }
          });
    }
    return List.copyOf(zones);
  }

  /** Returns the names of all configured SDN VNets ({@code GET /cluster/sdn/vnets}). */
  public List<String> listSdnVnets() {
    JsonNode data = client.get("/cluster/sdn/vnets");
    List<String> vnets = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(
          row -> {
            String vnet = row.path("vnet").asText(null);
            if (vnet != null && !vnet.isBlank()) {
              vnets.add(vnet);
            }
          });
    }
    return List.copyOf(vnets);
  }

  /** The status of a zone on one node, or null when the node does not have it. */
  public String nodeZoneStatus(String node, String zone) {
    requireNode(node);
    for (JsonNode row :
        client.get("/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/sdn/zones")) {
      if (zone.equals(row.path("zone").asText(null))) {
        return row.path("status").asText("");
      }
    }
    return null;
  }

  /** One VNet of a zone as a node reports it; {@code status} is {@code available} when it works. */
  public record NodeVnet(String vnet, String status, String message) {

    public boolean available() {
      return "available".equals(status);
    }
  }

  /** Returns the applied VNets of a zone on one node ({@code .../sdn/zones/{zone}/content}). */
  public List<NodeVnet> listNodeVnets(String node, String zone) {
    requireNode(node);
    JsonNode data =
        client.get(
            "/nodes/"
                + ProxmoxApiClient.encodeSegment(node)
                + "/sdn/zones/"
                + ProxmoxApiClient.encodeSegment(zone)
                + "/content");
    List<NodeVnet> vnets = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(
          row ->
              vnets.add(
                  new NodeVnet(
                      row.path("vnet").asText(null),
                      row.path("status").asText(null),
                      row.path("statusmsg").asText(null))));
    }
    return List.copyOf(vnets);
  }

  /**
   * Returns configured SDN zones mapped to their normalized lowercase type ({@code evpn}, {@code
   * vxlan}, {@code vlan}, ...). Rows without a zone name are skipped.
   */
  public Map<String, String> sdnZoneTypes() {
    JsonNode data = client.get("/cluster/sdn/zones");
    Map<String, String> zones = new LinkedHashMap<>();
    if (data.isArray()) {
      data.forEach(
          row -> {
            String zone = row.path("zone").asText(null);
            if (zone != null && !zone.isBlank()) {
              String type = row.path("type").asText(null);
              zones.put(zone, type == null ? null : type.toLowerCase());
            }
          });
    }
    return Map.copyOf(zones);
  }

  /**
   * Reads the datacenter firewall flag ({@code GET /cluster/firewall/options}).
   *
   * <p>Proxmox leaves {@code enable} out until the firewall has been switched on once.
   */
  public Boolean clusterFirewallEnabled() {
    JsonNode data = client.get("/cluster/firewall/options");
    if (!data.hasNonNull("enable")) {
      return false;
    }
    JsonNode enable = data.path("enable");
    if (enable.isBoolean()) {
      return enable.asBoolean();
    }
    return enable.asInt(0) == 1;
  }

  private static void requireNode(String node) {
    if (node == null || node.isBlank()) {
      throw new IllegalArgumentException("Proxmox node name is required");
    }
  }
}
