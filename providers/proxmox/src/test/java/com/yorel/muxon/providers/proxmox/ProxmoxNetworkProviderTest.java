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

import com.yorel.muxon.providers.network.FabricValidationRequest;
import com.yorel.muxon.providers.network.FabricValidationResult;
import com.yorel.muxon.providers.network.NetworkCapabilities;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxNetworkProviderTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxNetworkProvider provider() {
    return new ProxmoxNetworkProvider(server.baseUrl(), Map.of("apiToken", "t"));
  }

  private FabricValidationRequest request(Map<String, Object> config, String externalId) {
    return new FabricValidationRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "PROXMOX",
        "TENANT_OVERLAY",
        externalId,
        config,
        List.of());
  }

  private Map<String, Object> bridgeConfig() {
    return Map.of(
        "schemaVersion", 1,
        "realizationMode", "BRIDGE_VLAN",
        "bridge", "vmbr0",
        "bridgeType", "LINUX",
        "vlanPool", Map.of("start", 100, "end", 199),
        "mtu", 1500,
        "addressService", "EXTERNAL");
  }

  private void stubHealthyCluster() {
    server.enqueueGet(
        "/api2/json/nodes",
        "[{\"node\":\"pve1\",\"status\":\"online\"},{\"node\":\"pve2\",\"status\":\"online\"}]");
    String inventory =
        "[{\"iface\":\"enp1s0\",\"type\":\"eth\",\"active\":1,\"mtu\":1500},"
            + "{\"iface\":\"enp2s0\",\"type\":\"eth\",\"active\":1,\"mtu\":1500},"
            + "{\"iface\":\"vmbr0\",\"type\":\"bridge\",\"active\":1,"
            + "\"bridge_ports\":\"enp1s0 enp2s0\",\"bridge_vlan_aware\":1,\"mtu\":1500}]";
    server.enqueueGet("/api2/json/nodes/pve1/network", inventory);
    server.enqueueGet("/api2/json/nodes/pve2/network", inventory);
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet(
        "/api2/json/access/permissions",
        "{\"/\":{\"Sys.Audit\":1,\"SDN.Audit\":1,\"SDN.Allocate\":1,"
            + "\"VM.Config.Network\":1,\"VM.Config.Options\":1,\"Sys.Modify\":1}}");
  }

  @Test
  void declaresSdnAndBridgeVlanCapabilities() {
    NetworkCapabilities capabilities = provider().capabilities();

    assertTrue(capabilities.sdnSupported());
    assertTrue(capabilities.bridgeVlanSupported());
    assertTrue(capabilities.firewallSupported());
    assertTrue(capabilities.supportsMode("SDN"));
    assertTrue(capabilities.supportsMode("BRIDGE_VLAN"));
    assertFalse(capabilities.edgeServicesSupported());
  }

  @Test
  void healthyFabricValidatesUsable() throws Exception {
    stubHealthyCluster();

    FabricValidationResult result =
        provider().validateFabric(request(bridgeConfig(), "vmbr0")).get(30, TimeUnit.SECONDS);

    assertTrue(result.usable(), "errors: " + result.errors());
    assertEquals(2, result.nodeStatuses().size());
  }

  @Test
  void invalidConfigFailsClosedNamingField() throws Exception {
    Map<String, Object> bad = Map.of("schemaVersion", 99, "realizationMode", "BRIDGE_VLAN");

    FabricValidationResult result =
        provider().validateFabric(request(bad, null)).get(30, TimeUnit.SECONDS);

    assertFalse(result.usable());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("schemaVersion")));
    assertEquals(0, server.countRequests("GET", "/api2/json/nodes"));
  }

  @Test
  void externalIdMismatchFails() throws Exception {
    stubHealthyCluster();

    FabricValidationResult result =
        provider().validateFabric(request(bridgeConfig(), "vmbr9")).get(30, TimeUnit.SECONDS);

    assertFalse(result.usable());
    assertTrue(result.errors().stream().anyMatch(e -> e.contains("vmbr9")));
  }

  @Test
  void unreachableClusterFailsClosed() throws Exception {
    ProxmoxNetworkProvider unreachable =
        new ProxmoxNetworkProvider("http://127.0.0.1:1", Map.of("apiToken", "t"));

    FabricValidationResult result =
        unreachable.validateFabric(request(bridgeConfig(), null)).get(30, TimeUnit.SECONDS);

    assertFalse(result.usable());
    assertFalse(result.errors().isEmpty());
  }
}
