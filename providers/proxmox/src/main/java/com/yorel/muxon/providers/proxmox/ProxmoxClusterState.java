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

import java.util.List;
import java.util.Map;

/**
 * Point-in-time view of a Proxmox cluster for readiness evaluation, as collected by {@link
 * ProxmoxClusterInspector}.
 *
 * <p>Carries no credentials: node names, interface rows, zone names/types, a firewall flag, and
 * permission verdicts only. Safe to log and to embed in admin readiness output.
 */
public record ProxmoxClusterState(
    List<ClusterNode> nodes,
    Map<String, List<ProxmoxNodeNetwork>> nodeNetworks,
    Map<String, String> sdnZoneTypes,
    Boolean clusterFirewallEnabled,
    Map<String, PermissionVerdict> permissionVerdicts) {

  public ProxmoxClusterState {
    nodes = nodes == null ? List.of() : List.copyOf(nodes);
    nodeNetworks = nodeNetworks == null ? Map.of() : Map.copyOf(nodeNetworks);
    sdnZoneTypes = sdnZoneTypes == null ? Map.of() : Map.copyOf(sdnZoneTypes);
    permissionVerdicts = permissionVerdicts == null ? Map.of() : Map.copyOf(permissionVerdicts);
  }

  /** One cluster member from {@code GET /nodes}. */
  public record ClusterNode(String name, boolean online) {}

  /**
   * Outcome of a {@link ProxmoxRequiredPrivileges.CapabilityProbe} against {@code
   * /access/permissions}.
   */
  public enum PermissionVerdict {
    GRANTED,
    DENIED,
    UNKNOWN
  }

  public static ProxmoxClusterState empty() {
    return new ProxmoxClusterState(List.of(), Map.of(), Map.of(), null, Map.of());
  }
}
