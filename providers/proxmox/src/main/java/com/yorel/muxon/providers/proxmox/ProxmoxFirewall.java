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

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Proxmox firewall value objects.
 *
 * <p>A Muxon security group maps to one cluster-level firewall group; group references from VM
 * rules use the group name as the rule {@code action}, which is the PVE convention for nesting
 * security groups.
 */
public final class ProxmoxFirewall {

  private ProxmoxFirewall() {}

  /** One firewall rule row, for group rules and VM rules alike. */
  public record FirewallRule(
      Integer pos,
      String type,
      String action,
      String proto,
      String source,
      String dest,
      String sport,
      String dport,
      String comment,
      boolean enable,
      String log,
      String iface) {

    /** Builds a rule that jumps to a cluster security group (action = group name). */
    public static FirewallRule groupReference(String direction, String group) {
      if (!"in".equals(direction) && !"out".equals(direction)) {
        throw new IllegalArgumentException("Rule direction must be 'in' or 'out'");
      }
      if (group == null || group.isBlank()) {
        throw new IllegalArgumentException("Security group name is required");
      }
      return new FirewallRule(
          null, direction, group, null, null, null, null, null, null, true, null, null);
    }

    /** Serializes to PVE form params, omitting nulls; {@code enable} is always sent. */
    public Map<String, String> toParams() {
      Map<String, String> params = new LinkedHashMap<>();
      if (pos != null) {
        params.put("pos", String.valueOf(pos));
      }
      putIfPresent(params, "type", type);
      putIfPresent(params, "action", action);
      putIfPresent(params, "proto", proto);
      putIfPresent(params, "source", source);
      putIfPresent(params, "dest", dest);
      putIfPresent(params, "sport", sport);
      putIfPresent(params, "dport", dport);
      putIfPresent(params, "comment", comment);
      params.put("enable", enable ? "1" : "0");
      putIfPresent(params, "log", log);
      putIfPresent(params, "iface", iface);
      return params;
    }

    public static FirewallRule fromJson(JsonNode node) {
      return new FirewallRule(
          node.hasNonNull("pos") ? node.path("pos").asInt() : null,
          blankToNull(node.path("type").asText(null)),
          blankToNull(node.path("action").asText(null)),
          blankToNull(node.path("proto").asText(null)),
          blankToNull(node.path("source").asText(null)),
          blankToNull(node.path("dest").asText(null)),
          blankToNull(node.path("sport").asText(null)),
          blankToNull(node.path("dport").asText(null)),
          blankToNull(node.path("comment").asText(null)),
          node.path("enable").asInt(1) == 1,
          blankToNull(node.path("log").asText(null)),
          blankToNull(node.path("iface").asText(null)));
    }

    private static void putIfPresent(Map<String, String> params, String key, String value) {
      if (value != null) {
        params.put(key, value);
      }
    }

    private static String blankToNull(String value) {
      return value == null || value.isBlank() ? null : value;
    }
  }

  /** One IP-set entry row. */
  public record IpSetEntry(String cidr, String comment, boolean noMatch) {
    public Map<String, String> toParams() {
      Map<String, String> params = new LinkedHashMap<>();
      params.put("cidr", cidr);
      if (comment != null) {
        params.put("comment", comment);
      }
      if (noMatch) {
        params.put("nomatch", "1");
      }
      return params;
    }

    public static IpSetEntry fromJson(JsonNode node) {
      return new IpSetEntry(
          node.path("cidr").asText(null),
          blankToNull(node.path("comment").asText(null)),
          node.path("nomatch").asInt(0) == 1);
    }

    private static String blankToNull(String value) {
      return value == null || value.isBlank() ? null : value;
    }
  }

  /** Parses a rule array response into typed rows. */
  public static List<FirewallRule> parseRules(JsonNode data) {
    List<FirewallRule> rules = new ArrayList<>();
    if (data != null && data.isArray()) {
      data.forEach(row -> rules.add(FirewallRule.fromJson(row)));
    }
    return List.copyOf(rules);
  }

  /** Parses an IP-set entry array response into typed rows. */
  public static List<IpSetEntry> parseEntries(JsonNode data) {
    List<IpSetEntry> entries = new ArrayList<>();
    if (data != null && data.isArray()) {
      data.forEach(row -> entries.add(IpSetEntry.fromJson(row)));
    }
    return List.copyOf(entries);
  }
}
