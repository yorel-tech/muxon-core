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

import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.IpSetEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Proxmox firewall administration for security-group enforcement.
 *
 * <p>Covers the cluster level (security groups, group rules, IP sets) and the VM level (firewall
 * enable flag, group-reference rules, QEMU NIC rewiring). Group and IP-set creation are idempotent;
 * rule insertion is append-only by PVE design and callers de-duplicate via {@link #listGroupRules}
 * first.
 */
public final class ProxmoxFirewallAdmin {

  private final ProxmoxApiClient client;

  public ProxmoxFirewallAdmin(ProxmoxApiClient client) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    this.client = client;
  }

  /** Ensures a cluster security group exists; returns {@code true} when created here. */
  public boolean ensureGroup(String group, String comment) {
    requireNonBlank(group, "group");
    for (JsonNode row : listRows("/cluster/firewall/groups")) {
      if (group.equals(row.path("group").asText())) {
        return false;
      }
    }
    Map<String, String> params =
        comment == null ? Map.of("group", group) : Map.of("group", group, "comment", comment);
    try {
      client.postForm("/cluster/firewall/groups", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
    return true;
  }

  /** Deletes a cluster security group. */
  public void deleteGroup(String group) {
    requireNonBlank(group, "group");
    client.delete("/cluster/firewall/groups/" + ProxmoxApiClient.encodeSegment(group));
  }

  /** Lists the rules of a cluster security group in position order. */
  public List<FirewallRule> listGroupRules(String group) {
    requireNonBlank(group, "group");
    return ProxmoxFirewall.parseRules(
        client.get("/cluster/firewall/groups/" + ProxmoxApiClient.encodeSegment(group)));
  }

  /** Appends a rule to a cluster security group. */
  public void addGroupRule(String group, FirewallRule rule) {
    requireNonBlank(group, "group");
    if (rule == null) {
      throw new IllegalArgumentException("Firewall rule is required");
    }
    client.postForm(
        "/cluster/firewall/groups/" + ProxmoxApiClient.encodeSegment(group), rule.toParams());
  }

  /** Deletes a group rule by position. */
  public void deleteGroupRule(String group, int pos) {
    requireNonBlank(group, "group");
    client.delete("/cluster/firewall/groups/" + ProxmoxApiClient.encodeSegment(group) + "/" + pos);
  }

  /** Lists the rules of the whole cluster in position order. */
  public List<FirewallRule> listClusterRules() {
    return ProxmoxFirewall.parseRules(client.get("/cluster/firewall/rules"));
  }

  /** Adds a rule for the whole cluster, before the others. */
  public void addClusterRule(FirewallRule rule) {
    client.postForm("/cluster/firewall/rules", rule.toParams());
  }

  public void updateClusterRule(int pos, FirewallRule rule) {
    client.putForm("/cluster/firewall/rules/" + pos, rule.toParams());
  }

  public void deleteClusterRule(int pos) {
    client.delete("/cluster/firewall/rules/" + pos);
  }

  /** Ensures a cluster IP set exists; returns {@code true} when created here. */
  public boolean ensureIpSet(String name, String comment) {
    requireNonBlank(name, "ipset name");
    for (JsonNode row : listRows("/cluster/firewall/ipset")) {
      if (name.equals(row.path("name").asText())) {
        return false;
      }
    }
    Map<String, String> params =
        comment == null ? Map.of("name", name) : Map.of("name", name, "comment", comment);
    try {
      client.postForm("/cluster/firewall/ipset", params);
    } catch (ProxmoxApiException e) {
      if (!e.isAlreadyExists()) {
        throw e;
      }
    }
    return true;
  }

  /** Lists the entries of a cluster IP set. */
  public List<IpSetEntry> listIpSetEntries(String name) {
    requireNonBlank(name, "ipset name");
    return ProxmoxFirewall.parseEntries(
        client.get("/cluster/firewall/ipset/" + ProxmoxApiClient.encodeSegment(name)));
  }

  /** Adds a CIDR entry to a cluster IP set. */
  public void addIpSetEntry(String name, IpSetEntry entry) {
    requireNonBlank(name, "ipset name");
    if (entry == null || entry.cidr() == null || entry.cidr().isBlank()) {
      throw new IllegalArgumentException("IP-set entry with a CIDR is required");
    }
    client.postForm(
        "/cluster/firewall/ipset/" + ProxmoxApiClient.encodeSegment(name), entry.toParams());
  }

  /** Removes a CIDR entry from a cluster IP set. */
  public void deleteIpSetEntry(String name, String cidr) {
    requireNonBlank(name, "ipset name");
    requireNonBlank(cidr, "cidr");
    client.delete(
        "/cluster/firewall/ipset/"
            + ProxmoxApiClient.encodeSegment(name)
            + "/"
            + ProxmoxApiClient.encodeSegment(cidr));
  }

  /**
   * Comment stored on a cluster security group, or {@code null} when the group does not exist. An
   * empty string means the group exists with no comment.
   */
  public String findGroupComment(String group) {
    requireNonBlank(group, "group");
    for (JsonNode row : listRows("/cluster/firewall/groups")) {
      if (group.equals(row.path("group").asText())) {
        String comment = row.path("comment").asText("");
        return comment == null ? "" : comment;
      }
    }
    return null;
  }

  /** Comment stored on a cluster IP set, or {@code null} when the set does not exist. */
  public String findIpSetComment(String name) {
    requireNonBlank(name, "ipset name");
    for (JsonNode row : listRows("/cluster/firewall/ipset")) {
      if (name.equals(row.path("name").asText())) {
        String comment = row.path("comment").asText("");
        return comment == null ? "" : comment;
      }
    }
    return null;
  }

  /** Lists VM firewall rules in position order. */
  public List<FirewallRule> listVmRules(String node, long vmid) {
    return ProxmoxFirewall.parseRules(client.get(vmBase(node, vmid) + "/firewall/rules"));
  }

  /** Appends or inserts one VM firewall rule. */
  public void addVmRule(String node, long vmid, FirewallRule rule) {
    if (rule == null) {
      throw new IllegalArgumentException("Firewall rule is required");
    }
    client.postForm(vmBase(node, vmid) + "/firewall/rules", rule.toParams());
  }

  /** Deletes a VM firewall rule by position. */
  public void deleteVmRule(String node, long vmid, int pos) {
    client.delete(vmBase(node, vmid) + "/firewall/rules/" + pos);
  }

  /** Reads the VM firewall enable flag. Missing or unreadable state is not enabled. */
  public boolean isVmFirewallEnabled(String node, long vmid) {
    JsonNode data = client.get(vmBase(node, vmid) + "/firewall/options");
    return data.path("enable").asInt(0) == 1;
  }

  /** Enables or disables the firewall on a VM ({@code PUT .../firewall/options}). */
  public void setVmFirewallEnabled(String node, long vmid, boolean enabled) {
    client.putForm(vmBase(node, vmid) + "/firewall/options", Map.of("enable", enabled ? "1" : "0"));
  }

  /**
   * Attaches a cluster security group to a VM by appending an in/out group-reference rule to the VM
   * firewall.
   */
  public void referenceSecurityGroup(String node, long vmid, String direction, String group) {
    FirewallRule rule = FirewallRule.groupReference(direction, group);
    client.postForm(vmBase(node, vmid) + "/firewall/rules", rule.toParams());
  }

  /**
   * Rewrites one QEMU NIC device ({@code net0 ...}) on a VM, e.g. to move it onto a new bridge or
   * enable the per-NIC firewall flag.
   */
  public void updateQemuNic(String node, long vmid, String netId, String nicSpec) {
    requireNonBlank(netId, "NIC device id");
    requireNonBlank(nicSpec, "NIC spec");
    client.putForm(vmBase(node, vmid) + "/config", Map.of(netId, nicSpec));
  }

  private String vmBase(String node, long vmid) {
    requireNonBlank(node, "node");
    if (vmid <= 0) {
      throw new IllegalArgumentException("VMID must be positive");
    }
    return "/nodes/" + ProxmoxApiClient.encodeSegment(node) + "/qemu/" + vmid;
  }

  private List<JsonNode> listRows(String path) {
    JsonNode data = client.get(path);
    List<JsonNode> rows = new ArrayList<>();
    if (data.isArray()) {
      data.forEach(rows::add);
    }
    return rows;
  }

  private static void requireNonBlank(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Firewall " + field + " is required");
    }
  }
}
