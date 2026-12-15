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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Translates Muxon security-group rules into ordered Proxmox firewall rules.
 *
 * <p>Unmatched ingress is denied and unmatched egress is allowed. A peer security group becomes a
 * reference to that group's IP set; addresses that have not been learned are omitted, so they match
 * nothing.
 */
public final class ProxmoxSecurityGroupTranslator {

  /**
   * One Muxon rule. {@code sourceSecurityGroupId} null means the CIDR (or the world) is the peer.
   */
  public record RuleIntent(
      String direction,
      String protocol,
      Integer portMin,
      Integer portMax,
      String cidr,
      UUID sourceSecurityGroupId) {}

  /** Group, revision, ordered rules, and the addresses that belong in the peer IP set. */
  public record Policy(
      UUID securityGroupId,
      String groupName,
      String revision,
      List<FirewallRule> rules,
      List<IpSetMembers> ipSets) {

    public Policy {
      rules = rules == null ? List.of() : List.copyOf(rules);
      ipSets = ipSets == null ? List.of() : List.copyOf(ipSets);
    }
  }

  /** Known member addresses for one peer group. Unknown addresses are absent. */
  public record IpSetMembers(UUID securityGroupId, String name, List<String> cidrs) {
    public IpSetMembers {
      cidrs = cidrs == null ? List.of() : List.copyOf(cidrs);
    }
  }

  private ProxmoxSecurityGroupTranslator() {}

  public static Policy translate(
      UUID securityGroupId, List<RuleIntent> intents, java.util.Map<UUID, List<String>> known) {
    if (securityGroupId == null) {
      throw new IllegalArgumentException("security group id is required");
    }
    List<RuleIntent> rules = intents == null ? List.of() : intents;
    String revision = ProxmoxSecurityGroupNames.revision(canonical(rules));
    String comment = ProxmoxSecurityGroupNames.comment(securityGroupId, revision);
    List<FirewallRule> translated = new ArrayList<>();
    Set<UUID> peers = new LinkedHashSet<>();
    for (RuleIntent intent : rules) {
      translated.add(toRule(intent, comment));
      if (intent.sourceSecurityGroupId() != null) {
        peers.add(intent.sourceSecurityGroupId());
      }
    }
    translated.add(
        new FirewallRule(
            null, "in", "DROP", null, null, null, null, null, comment, true, null, null));
    translated.add(
        new FirewallRule(
            null, "out", "ACCEPT", null, null, null, null, null, comment, true, null, null));
    List<IpSetMembers> sets = new ArrayList<>();
    for (UUID peer : peers) {
      sets.add(
          new IpSetMembers(
              peer,
              ProxmoxSecurityGroupNames.ipSetName(peer),
              normalize(known == null ? List.of() : known.get(peer))));
    }
    return new Policy(
        securityGroupId,
        ProxmoxSecurityGroupNames.groupName(securityGroupId),
        revision,
        translated,
        sets);
  }

  private static FirewallRule toRule(RuleIntent intent, String comment) {
    String type = direction(intent.direction());
    String proto = protocol(intent.protocol());
    String ports = ports(intent.protocol(), intent.portMin(), intent.portMax());
    String source = null;
    String dest = null;
    if (intent.sourceSecurityGroupId() != null) {
      String ref = ProxmoxSecurityGroupNames.ipSetRef(intent.sourceSecurityGroupId());
      if ("in".equals(type)) {
        source = ref;
      } else {
        dest = ref;
      }
    } else if (intent.cidr() != null && !intent.cidr().isBlank()) {
      if ("in".equals(type)) {
        source = intent.cidr().trim();
      } else {
        dest = intent.cidr().trim();
      }
    }
    return new FirewallRule(
        null, type, "ACCEPT", proto, source, dest, null, ports, comment, true, null, null);
  }

  private static String direction(String direction) {
    if ("INGRESS".equalsIgnoreCase(direction)) {
      return "in";
    }
    if ("EGRESS".equalsIgnoreCase(direction)) {
      return "out";
    }
    throw new IllegalArgumentException("security-group direction must be INGRESS or EGRESS");
  }

  private static String protocol(String protocol) {
    if (protocol == null || "ALL".equalsIgnoreCase(protocol)) {
      return null;
    }
    if ("TCP".equalsIgnoreCase(protocol)) {
      return "tcp";
    }
    if ("UDP".equalsIgnoreCase(protocol)) {
      return "udp";
    }
    if ("ICMP".equalsIgnoreCase(protocol)) {
      return "icmp";
    }
    throw new IllegalArgumentException("unsupported security-group protocol '" + protocol + "'");
  }

  private static String ports(String protocol, Integer min, Integer max) {
    if (protocol == null
        || "ALL".equalsIgnoreCase(protocol)
        || "ICMP".equalsIgnoreCase(protocol)
        || min == null) {
      return null;
    }
    if (max == null || max.equals(min)) {
      return String.valueOf(min);
    }
    return min + ":" + max;
  }

  private static List<String> normalize(List<String> addresses) {
    if (addresses == null || addresses.isEmpty()) {
      return List.of();
    }
    List<String> cidrs = new ArrayList<>();
    for (String address : addresses) {
      if (address == null || address.isBlank()) {
        continue;
      }
      String trimmed = address.trim();
      cidrs.add(trimmed.contains("/") ? trimmed : trimmed + "/32");
    }
    return List.copyOf(cidrs);
  }

  private static String canonical(List<RuleIntent> intents) {
    StringBuilder text = new StringBuilder();
    for (RuleIntent intent : intents) {
      if (!text.isEmpty()) {
        text.append('\n');
      }
      text.append(intent.direction())
          .append('|')
          .append(intent.protocol())
          .append('|')
          .append(intent.cidr())
          .append('|')
          .append(intent.sourceSecurityGroupId())
          .append('|')
          .append(intent.portMin())
          .append('|')
          .append(intent.portMax());
    }
    return text.toString();
  }
}
