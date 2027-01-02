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

import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.ClusterNode;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.PermissionVerdict;
import com.yorel.muxon.providers.proxmox.ProxmoxRequiredPrivileges.CapabilityProbe;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;

/**
 * Live cluster inspection for readiness evaluation.
 *
 * <p>Collects nodes, per-node interface inventories, SDN zone types, the datacenter firewall flag,
 * and effective permission verdicts into one {@link ProxmoxClusterState}. Per-node inventory
 * failures are captured as {@code nodeErrors} (fail-closed downstream) rather than thrown;
 * cluster-level failures propagate as {@link ProxmoxApiException} except:
 *
 * <ul>
 *   <li>{@code 404} on SDN/firewall/permission endpoints degrades to empty/unknown (older or
 *       partially-initialized clusters) instead of aborting the whole inspection.
 *   <li>Any transport failure reading {@code /access/permissions} degrades every probe to {@code
 *       UNKNOWN} — evaluation warns instead of claiming least privilege it cannot see.
 * </ul>
 */
public final class ProxmoxClusterInspector {

  private final ProxmoxApiClient client;
  private final ProxmoxNetworkDiscovery discovery;

  public ProxmoxClusterInspector(ProxmoxApiClient client) {
    if (client == null) {
      throw new IllegalArgumentException("ProxmoxApiClient is required");
    }
    this.client = client;
    this.discovery = new ProxmoxNetworkDiscovery(client);
  }

  /** Inspect the cluster, restricted to {@code eligibleNodes} when non-empty. */
  public InspectionResult inspect(Set<String> eligibleNodes) {
    Set<String> eligible = eligibleNodes == null ? Set.of() : Set.copyOf(eligibleNodes);
    List<ClusterNode> members = discovery.listClusterNodes();
    List<ClusterNode> scope = scopeNodes(members, eligible);

    Map<String, List<ProxmoxNodeNetwork>> networks = new LinkedHashMap<>();
    Map<String, String> nodeErrors = new TreeMap<>();
    for (ClusterNode node : scope) {
      if (!node.online()) {
        continue;
      }
      try {
        networks.put(node.name(), discovery.listNodeNetworks(node.name()));
      } catch (ProxmoxApiException e) {
        nodeErrors.put(node.name(), e.getMessage());
      }
    }

    Map<String, String> zoneTypes = readZoneTypes();
    Boolean firewallEnabled = readFirewallFlag();
    Map<String, PermissionVerdict> verdicts = permissionVerdicts();

    ProxmoxClusterState state =
        new ProxmoxClusterState(scope, networks, zoneTypes, firewallEnabled, verdicts);
    return new InspectionResult(state, Map.copyOf(nodeErrors));
  }

  /** Inspection output: cluster state plus per-node inventory failures keyed by node name. */
  public record InspectionResult(ProxmoxClusterState state, Map<String, String> nodeErrors) {
    public InspectionResult {
      nodeErrors = nodeErrors == null ? Map.of() : Map.copyOf(nodeErrors);
    }
  }

  private List<ClusterNode> scopeNodes(List<ClusterNode> members, Set<String> eligible) {
    if (eligible.isEmpty()) {
      return List.copyOf(members);
    }
    Map<String, ClusterNode> byName = new LinkedHashMap<>();
    members.forEach(node -> byName.put(node.name(), node));
    List<ClusterNode> scope = new ArrayList<>();
    List<String> sorted = new ArrayList<>(eligible);
    sorted.sort(String::compareTo);
    for (String name : sorted) {
      ClusterNode member = byName.get(name);
      scope.add(member == null ? new ClusterNode(name, false) : member);
    }
    return List.copyOf(scope);
  }

  private Map<String, String> readZoneTypes() {
    try {
      return discovery.sdnZoneTypes();
    } catch (ProxmoxApiException e) {
      if (e.kind() == ProxmoxApiException.Kind.NOT_FOUND) {
        return Map.of();
      }
      throw e;
    }
  }

  private Boolean readFirewallFlag() {
    try {
      return discovery.clusterFirewallEnabled();
    } catch (ProxmoxApiException e) {
      if (e.kind() == ProxmoxApiException.Kind.NOT_FOUND) {
        return null;
      }
      throw e;
    }
  }

  /** What the account of Muxon may do, by the ID of each probe. */
  Map<String, PermissionVerdict> permissionVerdicts() {
    JsonNode data;
    try {
      // No params: PVE returns the caller's own effective permissions as
      // {"data": {"/path": {"PRIV": 1, ...}, ...}}.
      data = client.get("/access/permissions");
    } catch (ProxmoxApiException e) {
      return unknownVerdicts();
    }
    Map<String, PermissionVerdict> verdicts = new LinkedHashMap<>();
    for (CapabilityProbe probe : ProxmoxRequiredPrivileges.PROBES) {
      JsonNode pathNode = data.path(probe.path());
      if (pathNode.isMissingNode() || pathNode.isNull()) {
        verdicts.put(probe.id(), PermissionVerdict.UNKNOWN);
      } else if (pathNode.path(probe.privilege()).asInt(0) == 1) {
        verdicts.put(probe.id(), PermissionVerdict.GRANTED);
      } else {
        verdicts.put(probe.id(), PermissionVerdict.DENIED);
      }
    }
    for (List<CapabilityProbe> optional :
        List.of(
            ProxmoxRequiredPrivileges.BACKUP_PROBES,
            ProxmoxRequiredPrivileges.DEVICE_PROBES,
            ProxmoxRequiredPrivileges.MOVE_PROBES)) {
      for (CapabilityProbe probe : optional) {
        verdicts.put(
            probe.id(),
            ProxmoxBackups.has(data, probe.privilege(), probe.path())
                ? PermissionVerdict.GRANTED
                : PermissionVerdict.DENIED);
      }
    }
    return Map.copyOf(verdicts);
  }

  private Map<String, PermissionVerdict> unknownVerdicts() {
    Map<String, PermissionVerdict> verdicts = new LinkedHashMap<>();
    for (CapabilityProbe probe : ProxmoxRequiredPrivileges.PROBES) {
      verdicts.put(probe.id(), PermissionVerdict.UNKNOWN);
    }
    return Map.copyOf(verdicts);
  }
}
