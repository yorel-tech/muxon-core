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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxNetworkDiscoveryTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxNetworkDiscovery discovery() {
    return new ProxmoxNetworkDiscovery(
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")));
  }

  @Test
  void parsesBridgesBondsAndPhysicalNics() {
    server.enqueueGet(
        "/api2/json/nodes/pve1/network",
        "["
            + "{\"iface\":\"enp1s0\",\"type\":\"eth\",\"active\":1,\"mtu\":1500,\"unexpected_future_field\":true},"
            + "{\"iface\":\"bond0\",\"type\":\"bond\",\"active\":1,\"slaves\":\"enp1s0 enp2s0\"},"
            + "{\"iface\":\"vmbr0\",\"type\":\"bridge\",\"active\":1,\"bridge_ports\":\"bond0\",\"bridge_vlan_aware\":1},"
            + "{\"iface\":\"vmbr0.40\",\"type\":\"vlan\",\"active\":0}"
            + "]");

    List<ProxmoxNodeNetwork> networks = discovery().listNodeNetworks("pve1");

    assertEquals(4, networks.size());
    ProxmoxNodeNetwork nic = networks.get(0);
    assertTrue(nic.isPhysical());
    assertEquals(1500, nic.mtu());
    ProxmoxNodeNetwork bond = networks.get(1);
    assertTrue(bond.isBond());
    assertEquals(List.of("enp1s0", "enp2s0"), bond.slaves());
    ProxmoxNodeNetwork bridge = networks.get(2);
    assertTrue(bridge.isBridge());
    assertTrue(bridge.vlanAware());
    assertEquals(List.of("bond0"), bridge.bridgePorts());
    assertFalse(networks.get(3).active());
  }

  @Test
  void emptyInventoryYieldsEmptyList() {
    server.enqueueGet("/api2/json/nodes/pve1/network", "[]");

    assertTrue(discovery().listNodeNetworks("pve1").isEmpty());
  }

  @Test
  void listsSdnZonesAndVnetsSkippingBlankRows() {
    server.enqueueGet(
        "/api2/json/cluster/sdn/zones",
        "[{\"zone\":\"evpn-prod\"},{\"zone\":\"\"},{\"zone\":\"vlan-lab\"}]");
    server.enqueueGet("/api2/json/cluster/sdn/vnets", "[{\"vnet\":\"vnet-10\"}]");

    assertEquals(List.of("evpn-prod", "vlan-lab"), discovery().listSdnZones());
    assertEquals(List.of("vnet-10"), discovery().listSdnVnets());
  }

  @Test
  void blankNodeRejected() {
    assertThrows(IllegalArgumentException.class, () -> discovery().listNodeNetworks("  "));
  }

  @Test
  void aFirewallThatWasNeverSwitchedOnIsOff() {
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"digest\":\"da39\"}");
    assertEquals(Boolean.FALSE, discovery().clusterFirewallEnabled());
  }

  @Test
  void nodeVnetsKeepTheReasonOfAProblem() {
    server.enqueueGet(
        "/api2/json/nodes/pve1/sdn/zones/zone1/content",
        "[{\"vnet\":\"a\",\"status\":\"available\"},"
            + "{\"vnet\":\"b\",\"status\":\"error\",\"statusmsg\":\"vnet is not generated\"}]");
    List<ProxmoxNetworkDiscovery.NodeVnet> vnets = discovery().listNodeVnets("pve1", "zone1");
    assertTrue(vnets.get(0).available());
    assertFalse(vnets.get(1).available());
    assertEquals("vnet is not generated", vnets.get(1).message());
  }
}
