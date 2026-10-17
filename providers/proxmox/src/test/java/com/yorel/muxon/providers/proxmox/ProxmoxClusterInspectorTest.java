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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxClusterInspector.InspectionResult;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.PermissionVerdict;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxClusterInspectorTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxClusterInspector inspector() {
    return new ProxmoxClusterInspector(
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")));
  }

  private void stubHealthyCluster() {
    server.enqueueGet(
        "/api2/json/nodes", "[{\"node\":\"pve1\",\"status\":\"online\"},{\"node\":\"pve2\",\"status\":\"online\"}]");
    server.enqueueGet(
        "/api2/json/nodes/pve1/network",
        "[{\"iface\":\"vmbr0\",\"type\":\"bridge\",\"active\":1,\"bridge_ports\":\"enp1s0\",\"bridge_vlan_aware\":1},"
            + "{\"iface\":\"enp1s0\",\"type\":\"eth\",\"active\":1,\"mtu\":1500}]");
    server.enqueueGet(
        "/api2/json/nodes/pve2/network",
        "[{\"iface\":\"vmbr0\",\"type\":\"bridge\",\"active\":1,\"bridge_ports\":\"enp1s0\",\"bridge_vlan_aware\":1},"
            + "{\"iface\":\"enp1s0\",\"type\":\"eth\",\"active\":1,\"mtu\":1500}]");
    server.enqueueGet(
        "/api2/json/cluster/sdn/zones", "[{\"zone\":\"evpn-prod\",\"type\":\"vxlan\"}]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet(
        "/api2/json/access/permissions",
        "{"
            + "\"/\":{\"Sys.Audit\":1,\"SDN.Audit\":1,\"SDN.Allocate\":1,\"VM.Config.Network\":1,"
            + "\"VM.Config.Options\":1,\"Sys.Modify\":1},"
            + "\"/sdn/zones/evpn-prod\":{\"SDN.Audit\":1}}");
  }

  @Test
  void collectsNodesNetworksZonesFirewallAndPermissions() {
    stubHealthyCluster();

    InspectionResult result = inspector().inspect(Set.of());

    assertTrue(result.nodeErrors().isEmpty());
    assertEquals(2, result.state().nodes().size());
    assertEquals(2, result.state().nodeNetworks().size());
    assertEquals(Map.of("evpn-prod", "vxlan"), result.state().sdnZoneTypes());
    assertEquals(Boolean.TRUE, result.state().clusterFirewallEnabled());
    assertEquals(
        PermissionVerdict.GRANTED, result.state().permissionVerdicts().get("mutate-firewall"));
    assertEquals(
        PermissionVerdict.GRANTED, result.state().permissionVerdicts().get("mutate-sdn"));
  }

  @Test
  void offlineNodesAreSkippedForInventory() {
    server.enqueueGet(
        "/api2/json/nodes", "[{\"node\":\"pve1\",\"status\":\"online\"},{\"node\":\"down\",\"status\":\"unknown\"}]");
    server.enqueueGet("/api2/json/nodes/pve1/network", "[]");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet("/api2/json/access/permissions", "{}");

    InspectionResult result = inspector().inspect(Set.of());

    assertEquals(2, result.state().nodes().size());
    assertFalse(result.state().nodeNetworks().containsKey("down"));
    assertEquals(0, server.countRequests("GET", "/api2/json/nodes/down/network"));
  }

  @Test
  void eligibleFilterScopesToNamedNodes() {
    stubHealthyCluster();

    InspectionResult result = inspector().inspect(Set.of("pve2"));

    assertEquals(1, result.state().nodes().size());
    assertEquals("pve2", result.state().nodes().get(0).name());
    assertEquals(0, server.countRequests("GET", "/api2/json/nodes/pve1/network"));
  }

  @Test
  void perNodeInventoryFailureIsCapturedNotThrown() {
    server.enqueueGet("/api2/json/nodes", "[{\"node\":\"pve1\",\"status\":\"online\"}]");
    server.enqueue("GET", "/api2/json/nodes/pve1/network", 500, "{\"errors\":{}}");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet("/api2/json/access/permissions", "{}");

    InspectionResult result = inspector().inspect(Set.of());

    assertEquals(1, result.nodeErrors().size());
    assertTrue(result.nodeErrors().containsKey("pve1"));
  }

  @Test
  void unreadablePermissionsDegradeToUnknown() {
    server.enqueueGet("/api2/json/nodes", "[]");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueue("GET", "/api2/json/access/permissions", 500, "{\"errors\":{}}");

    InspectionResult result = inspector().inspect(Set.of());

    assertTrue(
        result.state().permissionVerdicts().values().stream()
            .allMatch(v -> v == PermissionVerdict.UNKNOWN));
  }

  @Test
  void readOnlyTokenDeniesMutations() {
    server.enqueueGet("/api2/json/nodes", "[]");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet(
        "/api2/json/access/permissions", "{\"/\":{\"Sys.Audit\":1,\"SDN.Audit\":1}}");

    InspectionResult result = inspector().inspect(Set.of());

    assertEquals(
        PermissionVerdict.GRANTED, result.state().permissionVerdicts().get("audit-nodes"));
    assertEquals(
        PermissionVerdict.DENIED, result.state().permissionVerdicts().get("mutate-sdn"));
    assertEquals(
        PermissionVerdict.DENIED, result.state().permissionVerdicts().get("mutate-firewall"));
    assertEquals(
        PermissionVerdict.DENIED, result.state().permissionVerdicts().get("mutate-vm-network"));
  }
}
