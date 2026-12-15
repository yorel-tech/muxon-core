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
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.IpSetMembers;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.Policy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Installs one security-group policy. Deny-unmatched ingress is posted before allow rules are
 * inserted ahead of it. Operator rules and IP-set entries without a Muxon marker are left in place.
 * A second apply of the same revision posts nothing new.
 */
public final class ProxmoxSecurityGroupApplier {

  /** One rule to insert. {@code pos} null appends; {@code 0} inserts ahead of the deny rule. */
  public record StagedAdd(FirewallRule rule, Integer pos) {}

  /** Deletes of managed rules (highest position first) and the adds still required. */
  public record Plan(List<FirewallRule> deletes, List<StagedAdd> adds) {
    public Plan {
      deletes = deletes == null ? List.of() : List.copyOf(deletes);
      adds = adds == null ? List.of() : List.copyOf(adds);
    }

    public boolean unchanged() {
      return deletes.isEmpty() && adds.isEmpty();
    }
  }

  private final ProxmoxFirewallAdmin admin;

  public ProxmoxSecurityGroupApplier(ProxmoxFirewallAdmin admin) {
    if (admin == null) {
      throw new IllegalArgumentException("firewall admin is required");
    }
    this.admin = admin;
  }

  /** Pure reconcile plan. Unmanaged rules are never selected for deletion. */
  public static Plan plan(List<FirewallRule> current, Policy policy) {
    List<FirewallRule> existing = current == null ? List.of() : current;
    List<FirewallRule> deletes = new ArrayList<>();
    for (FirewallRule rule : existing) {
      if (ProxmoxSecurityGroupNames.ownedBy(rule.comment(), policy.securityGroupId())
          && !matchesDesired(rule, policy.rules())) {
        deletes.add(rule);
      }
    }
    deletes.sort((left, right) -> Integer.compare(pos(right), pos(left)));
    List<StagedAdd> adds = new ArrayList<>();
    FirewallRule deny = denyRule(policy.rules());
    FirewallRule allowEgress = defaultEgress(policy.rules());
    if (!contains(existing, deny)) {
      adds.add(new StagedAdd(deny, null));
    }
    List<FirewallRule> allows = new ArrayList<>();
    for (FirewallRule rule : policy.rules()) {
      if (rule != deny && rule != allowEgress) {
        allows.add(rule);
      }
    }
    for (int i = allows.size() - 1; i >= 0; i--) {
      if (!contains(existing, allows.get(i))) {
        adds.add(new StagedAdd(allows.get(i), 0));
      }
    }
    if (!contains(existing, allowEgress)) {
      adds.add(new StagedAdd(allowEgress, null));
    }
    return new Plan(deletes, adds);
  }

  /**
   * Creates or replaces the managed group and IP sets. A same-name object without this security
   * group's marker is refused and not modified.
   */
  public void applyGroup(Policy policy) {
    requireOwnedSlot(
        admin.findGroupComment(policy.groupName()), policy.securityGroupId(), policy.groupName());
    admin.ensureGroup(
        policy.groupName(),
        ProxmoxSecurityGroupNames.comment(policy.securityGroupId(), policy.revision()));
    for (IpSetMembers members : policy.ipSets()) {
      syncIpSet(members, policy.revision());
    }
    Plan plan = plan(admin.listGroupRules(policy.groupName()), policy);
    for (FirewallRule rule : plan.deletes()) {
      admin.deleteGroupRule(policy.groupName(), rule.pos());
    }
    for (StagedAdd add : plan.adds()) {
      FirewallRule rule = add.pos() == null ? add.rule() : withPos(add.rule(), add.pos());
      admin.addGroupRule(policy.groupName(), rule);
    }
    if (!observedMatches(admin.listGroupRules(policy.groupName()), policy)) {
      throw new IllegalStateException(
          "security group "
              + policy.securityGroupId()
              + " was not observed at revision "
              + policy.revision());
    }
  }

  /**
   * Enables the VM firewall and the NIC flag, and references the group on {@code iface} (for
   * example {@code net0}). Returns after the enable flag and the managed rules are observed.
   */
  public void applyNic(String node, long vmid, String iface, String nicDevice, Policy policy) {
    applyGroup(policy);
    String comment = ProxmoxSecurityGroupNames.comment(policy.securityGroupId(), policy.revision());
    List<FirewallRule> vmRules = admin.listVmRules(node, vmid);
    if (!references(vmRules, "in", policy.groupName(), iface)) {
      admin.addVmRule(node, vmid, reference("in", policy.groupName(), iface, comment));
    }
    if (!references(vmRules, "out", policy.groupName(), iface)) {
      admin.addVmRule(node, vmid, reference("out", policy.groupName(), iface, comment));
    }
    admin.setVmFirewallEnabled(node, vmid, true);
    if (nicDevice != null && !nicDevice.contains("firewall=1")) {
      String withFlag =
          nicDevice.endsWith(",") ? nicDevice + "firewall=1" : nicDevice + ",firewall=1";
      admin.updateQemuNic(node, vmid, iface, withFlag);
    }
    if (!admin.isVmFirewallEnabled(node, vmid)
        || !observedMatches(admin.listGroupRules(policy.groupName()), policy)) {
      throw new IllegalStateException(
          "firewall policy for VM " + vmid + " was not observed; the VM stays non-active");
    }
  }

  private void syncIpSet(IpSetMembers members, String revision) {
    UUID ownerId = members.securityGroupId();
    requireOwnedSlot(admin.findIpSetComment(members.name()), ownerId, members.name());
    admin.ensureIpSet(members.name(), ProxmoxSecurityGroupNames.comment(ownerId, revision));
    String comment = ProxmoxSecurityGroupNames.comment(ownerId, revision);
    List<IpSetEntry> current = admin.listIpSetEntries(members.name());
    for (String cidr : members.cidrs()) {
      if (current.stream().noneMatch(entry -> cidr.equals(entry.cidr()))) {
        admin.addIpSetEntry(members.name(), new IpSetEntry(cidr, comment, false));
      }
    }
    for (IpSetEntry entry : current) {
      if (ProxmoxSecurityGroupNames.ownedBy(entry.comment(), ownerId)
          && !members.cidrs().contains(entry.cidr())) {
        admin.deleteIpSetEntry(members.name(), entry.cidr());
      }
    }
  }

  private static void requireOwnedSlot(String comment, UUID securityGroupId, String name) {
    if (comment == null) {
      return;
    }
    if (!ProxmoxSecurityGroupNames.ownedBy(comment, securityGroupId)) {
      throw new IllegalStateException(
          "firewall object '"
              + name
              + "' exists without Muxon ownership for security group "
              + securityGroupId
              + "; it was not modified");
    }
  }

  static boolean observedMatches(List<FirewallRule> current, Policy policy) {
    for (FirewallRule desired : policy.rules()) {
      if (!contains(current, desired)) {
        return false;
      }
    }
    return current.stream()
        .anyMatch(
            rule ->
                "in".equals(rule.type())
                    && "DROP".equals(rule.action())
                    && ProxmoxSecurityGroupNames.ownedBy(rule.comment(), policy.securityGroupId()));
  }

  private static boolean contains(List<FirewallRule> current, FirewallRule desired) {
    for (FirewallRule rule : current) {
      if (matchesDesired(rule, List.of(desired))) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesDesired(FirewallRule rule, List<FirewallRule> desired) {
    for (FirewallRule candidate : desired) {
      if (eq(rule.type(), candidate.type())
          && eq(rule.action(), candidate.action())
          && eq(rule.proto(), candidate.proto())
          && eq(rule.source(), candidate.source())
          && eq(rule.dest(), candidate.dest())
          && eq(rule.dport(), candidate.dport())
          && eq(rule.iface(), candidate.iface())
          && eq(rule.comment(), candidate.comment())) {
        return true;
      }
    }
    return false;
  }

  private static FirewallRule denyRule(List<FirewallRule> rules) {
    for (FirewallRule rule : rules) {
      if ("in".equals(rule.type()) && "DROP".equals(rule.action())) {
        return rule;
      }
    }
    throw new IllegalArgumentException("translated policy is missing the ingress DROP rule");
  }

  private static FirewallRule defaultEgress(List<FirewallRule> rules) {
    FirewallRule last = rules.get(rules.size() - 1);
    if (!"out".equals(last.type()) || !"ACCEPT".equals(last.action())) {
      throw new IllegalArgumentException("translated policy is missing the egress ACCEPT rule");
    }
    return last;
  }

  private static FirewallRule reference(
      String direction, String group, String iface, String comment) {
    return new FirewallRule(
        null, direction, group, null, null, null, null, null, comment, true, null, iface);
  }

  private static boolean references(
      List<FirewallRule> rules, String direction, String group, String iface) {
    for (FirewallRule rule : rules) {
      if (direction.equals(rule.type()) && group.equals(rule.action()) && eq(iface, rule.iface())) {
        return true;
      }
    }
    return false;
  }

  private static FirewallRule withPos(FirewallRule rule, int pos) {
    return new FirewallRule(
        pos,
        rule.type(),
        rule.action(),
        rule.proto(),
        rule.source(),
        rule.dest(),
        rule.sport(),
        rule.dport(),
        rule.comment(),
        rule.enable(),
        rule.log(),
        rule.iface());
  }

  private static int pos(FirewallRule rule) {
    return rule.pos() == null ? -1 : rule.pos();
  }

  private static boolean eq(String left, String right) {
    return left == null ? right == null : left.equals(right);
  }
}
