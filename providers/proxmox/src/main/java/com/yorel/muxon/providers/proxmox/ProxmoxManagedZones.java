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

import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.ManagedZone;
import com.yorel.muxon.providers.network.ManagedZoneSpec;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.ClusterNode;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.PermissionVerdict;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxRequiredPrivileges.CapabilityProbe;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnVnet;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnZone;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Sleeper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Creates, adjusts and deletes the VXLAN zones that Muxon owns, with the firewall rule that lets
 * their traffic through between the nodes.
 *
 * <p>A zone has no comment field, so the caller's record says whether Muxon created it.
 */
final class ProxmoxManagedZones {

  static final String VXLAN_PORT = "4789";

  private final ProxmoxSdnAdmin sdn;
  private final ProxmoxNetworkDiscovery discovery;
  private final ProxmoxClusterInspector inspector;
  private final ProxmoxFirewallAdmin firewall;
  private final ProxmoxTaskPoller poller;
  private final ProxmoxSdnApplyCoordinator coordinator;
  private final Duration convergeTimeout;
  private final Sleeper sleeper;

  ProxmoxManagedZones(
      ProxmoxApiClient client,
      ProxmoxSdnApplyCoordinator coordinator,
      Duration convergeTimeout,
      Sleeper sleeper) {
    this.sdn = new ProxmoxSdnAdmin(client);
    this.discovery = new ProxmoxNetworkDiscovery(client);
    this.inspector = new ProxmoxClusterInspector(client);
    this.firewall = new ProxmoxFirewallAdmin(client);
    this.poller = new ProxmoxTaskPoller(client);
    this.coordinator = coordinator;
    this.convergeTimeout = convergeTimeout;
    this.sleeper = sleeper;
  }

  /** The zone for a provider network. Proxmox allows at most 8 letters and digits. */
  static String zoneFor(UUID fabricNetworkId) {
    return ProxmoxVnetNaming.nameFor(fabricNetworkId);
  }

  /**
   * Makes the cluster match {@code spec}, and changes nothing when it does already.
   *
   * @param beforeCreate called before the zone is created. It has to record the claim, so that a
   *     later attempt knows that the zone is Muxon's.
   */
  ManagedZone ensure(ManagedZoneSpec spec, Runnable beforeCreate) {
    requireRights();
    List<ClusterNode> nodes = discovery.listClusterNodes();
    Map<String, String> peers = new TreeMap<>();
    Map<String, Integer> underlayMtus = new TreeMap<>();
    for (ClusterNode node : nodes) {
      readNode(node, spec, peers, underlayMtus);
    }
    if (peers.isEmpty()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNAVAILABLE, "the Proxmox cluster reports no nodes");
    }
    int mtu = mtu(spec, underlayMtus);

    SdnZone existing = sdn.getZone(spec.zoneId());
    requireOwned(spec, existing);
    allowVxlan(spec.fabricNetworkId(), peers);
    long generation = coordinator.nextGeneration();
    SdnZone wanted = new SdnZone(spec.zoneId(), "vxlan", List.copyOf(peers.values()), mtu);
    if (existing == null) {
      beforeCreate.run();
      sdn.createZone(wanted);
    } else if (!samePeers(existing, wanted) || !Objects.equals(existing.mtu(), wanted.mtu())) {
      sdn.updateZone(wanted);
    } else if (nodesWhere(status -> !applied(status), spec.zoneId()).isEmpty()) {
      return new ManagedZone(spec.zoneId(), mtu, peers);
    }
    apply(generation);
    awaitNone("is not available after the apply", status -> !applied(status), spec.zoneId());
    return new ManagedZone(spec.zoneId(), mtu, peers);
  }

  /** Removes the zone and its firewall rule. Succeeds when they are gone already. */
  void delete(ManagedZoneSpec spec) {
    if (!spec.claimed()) {
      return;
    }
    requireRights();
    if (sdn.getZone(spec.zoneId()) != null) {
      List<String> vnets =
          sdn.listVnets().stream()
              .filter(vnet -> spec.zoneId().equals(vnet.zone()))
              .map(SdnVnet::vnet)
              .toList();
      if (!vnets.isEmpty()) {
        throw new NetworkProviderException(
            ProviderErrorCategory.CONFLICT,
            "SDN zone '" + spec.zoneId() + "' still has the networks " + vnets);
      }
      long generation = coordinator.nextGeneration();
      sdn.deleteZone(spec.zoneId());
      apply(generation);
    } else if (!nodesWhere(Objects::nonNull, spec.zoneId()).isEmpty()) {
      // An earlier attempt may have stopped between the delete and the apply.
      apply(coordinator.nextGeneration());
    }
    awaitNone("is still present after the delete", Objects::nonNull, spec.zoneId());
    removeRules(rulesOf(spec.fabricNetworkId()));
  }

  private void requireRights() {
    Map<String, PermissionVerdict> verdicts = inspector.permissionVerdicts();
    for (CapabilityProbe probe :
        List.of(
            ProxmoxRequiredPrivileges.AUDIT_NODES,
            ProxmoxRequiredPrivileges.AUDIT_SDN,
            ProxmoxRequiredPrivileges.MUTATE_SDN,
            ProxmoxRequiredPrivileges.MUTATE_FIREWALL)) {
      if (verdicts.get(probe.id()) == PermissionVerdict.DENIED) {
        throw new NetworkProviderException(
            ProviderErrorCategory.PERMISSION_DENIED,
            "the Proxmox account of Muxon lacks '"
                + probe.privilege()
                + "' on '"
                + probe.path()
                + "', which is needed to "
                + probe.operation());
      }
    }
  }

  private void readNode(
      ClusterNode node,
      ManagedZoneSpec spec,
      Map<String, String> peers,
      Map<String, Integer> underlayMtus) {
    if (!node.online()) {
      String known = spec.knownPeers().get(node.name());
      if (known == null) {
        throw new NetworkProviderException(
            ProviderErrorCategory.UNAVAILABLE,
            "node '"
                + node.name()
                + "' is offline, so its address on '"
                + spec.underlayBridge()
                + "' cannot be read");
      }
      peers.put(node.name(), known);
      return;
    }
    List<ProxmoxNodeNetwork> networks = discovery.listNodeNetworks(node.name());
    ProxmoxNodeNetwork bridge =
        networks.stream()
            .filter(network -> spec.underlayBridge().equals(network.iface()))
            .findFirst()
            .orElseThrow(
                () ->
                    new NetworkProviderException(
                        ProviderErrorCategory.INVALID_CONFIGURATION,
                        "node '"
                            + node.name()
                            + "' has no bridge '"
                            + spec.underlayBridge()
                            + "'"));
    if (bridge.address() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "node '"
              + node.name()
              + "' has no IPv4 address on bridge '"
              + spec.underlayBridge()
              + "'. The nodes need one there to exchange VXLAN traffic.");
    }
    peers.put(node.name(), bridge.address());
    underlayMtus.put(node.name(), ProxmoxFabricReadiness.underlayMtu(networks, bridge));
  }

  /** The MTU is chosen once, because the network cards of existing VMs depend on it. */
  private static int mtu(ManagedZoneSpec spec, Map<String, Integer> underlayMtus) {
    Integer configured =
        spec.underlayMtu() == null
            ? null
            : Integer.valueOf(spec.underlayMtu() - FabricNetworkConfigCodec.VXLAN_OVERHEAD_BYTES);
    int mtu = spec.zoneMtu() != null ? spec.zoneMtu() : configured != null ? configured : 0;
    int required = Math.max(mtu, FabricNetworkConfigCodec.MIN_TENANT_MTU);
    for (Map.Entry<String, Integer> node : underlayMtus.entrySet()) {
      int possible = node.getValue() - FabricNetworkConfigCodec.VXLAN_OVERHEAD_BYTES;
      if (possible < required) {
        throw new NetworkProviderException(
            ProviderErrorCategory.INVALID_CONFIGURATION,
            "node '"
                + node.getKey()
                + "' has an MTU of "
                + node.getValue()
                + " on bridge '"
                + spec.underlayBridge()
                + "', but "
                + (required + FabricNetworkConfigCodec.VXLAN_OVERHEAD_BYTES)
                + " is needed");
      }
    }
    if (mtu > 0) {
      return mtu;
    }
    return underlayMtus.values().stream().mapToInt(Integer::intValue).min().orElseThrow()
        - FabricNetworkConfigCodec.VXLAN_OVERHEAD_BYTES;
  }

  private static void requireOwned(ManagedZoneSpec spec, SdnZone existing) {
    if (existing != null && !(spec.claimed() && "vxlan".equalsIgnoreCase(existing.type()))) {
      throw new NetworkProviderException(
          ProviderErrorCategory.CONFLICT,
          "SDN zone '"
              + spec.zoneId()
              + "' exists in Proxmox already, and Muxon did not create it. Rename or remove it, and"
              + " try again.");
    }
  }

  private static boolean samePeers(SdnZone one, SdnZone other) {
    return Set.copyOf(one.peers()).equals(Set.copyOf(other.peers()));
  }

  // ---- firewall ----

  private void allowVxlan(UUID fabricNetworkId, Map<String, String> peers) {
    List<FirewallRule> rules = rulesOf(fabricNetworkId);
    String addresses = String.join(",", new TreeSet<>(peers.values()));
    FirewallRule wanted =
        new FirewallRule(
            null,
            "in",
            "ACCEPT",
            "udp",
            addresses,
            addresses,
            null,
            VXLAN_PORT,
            comment(fabricNetworkId),
            true,
            null,
            null);
    if (peers.size() < 2) {
      removeRules(rules);
    } else if (rules.isEmpty()) {
      firewall.addClusterRule(wanted);
    } else {
      removeRules(rules.subList(1, rules.size()));
      if (!wanted.toParams().equals(withoutPosition(rules.getFirst()).toParams())) {
        firewall.updateClusterRule(rules.getFirst().pos(), wanted);
      }
    }
  }

  private static FirewallRule withoutPosition(FirewallRule rule) {
    return new FirewallRule(
        null,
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

  /** Each delete moves the rules after it, so the last one goes first. */
  private void removeRules(List<FirewallRule> rules) {
    List<FirewallRule> last = new ArrayList<>(rules);
    last.sort((one, other) -> Integer.compare(other.pos(), one.pos()));
    last.forEach(rule -> firewall.deleteClusterRule(rule.pos()));
  }

  private List<FirewallRule> rulesOf(UUID fabricNetworkId) {
    String comment = comment(fabricNetworkId);
    return firewall.listClusterRules().stream()
        .filter(rule -> rule.pos() != null && comment.equals(rule.comment()))
        .toList();
  }

  private static String comment(UUID fabricNetworkId) {
    return "muxon vxlan network=" + fabricNetworkId;
  }

  // ---- apply ----

  private void apply(long generation) {
    try {
      coordinator.awaitApplied(
          generation,
          () -> {
            String upid = sdn.applySdn();
            poller.awaitOrThrow(
                ProxmoxSdnApplyCoordinator.nodeFromUpid(upid), upid, Duration.ofMinutes(5));
            return null;
          });
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("the SDN apply was interrupted", e);
    }
  }

  /** An error of a zone comes from one of its networks. The zone itself is there. */
  private static boolean applied(String status) {
    return "available".equals(status) || "error".equals(status);
  }

  /** The apply task only warns when a node fails to reload, so each node is asked. */
  private void awaitNone(String problem, Predicate<String> bad, String zone) {
    Instant deadline = Instant.now().plus(convergeTimeout);
    while (true) {
      List<String> nodes = nodesWhere(bad, zone);
      if (nodes.isEmpty()) {
        return;
      }
      if (!Instant.now().isBefore(deadline)) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "SDN zone '" + zone + "' " + problem + " on nodes " + nodes);
      }
      try {
        sleeper.sleep(Duration.ofSeconds(2));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT, -1, "waiting for the SDN zone was interrupted");
      }
    }
  }

  /** The online nodes whose status for the zone, null when they do not have it, matches. */
  private List<String> nodesWhere(Predicate<String> matches, String zone) {
    return discovery.listClusterNodes().stream()
        .filter(ClusterNode::online)
        .map(ClusterNode::name)
        .filter(node -> matches.test(discovery.nodeZoneStatus(node, zone)))
        .toList();
  }
}
