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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetSpec;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Bridge/VLAN handles resolve to bridge plus tag and never create host interfaces. */
class ProxmoxBridgeVlanProvisionerTest {

  private static final UUID PROVIDER = UUID.randomUUID();
  private static final UUID SUBNET = UUID.randomUUID();

  private MockPveServer server;

  private ProxmoxBridgeVlanProvisioner provisioner(Boolean edgeAvailable) {
    return new ProxmoxBridgeVlanProvisioner(
        new ProxmoxClusterInspector(
            new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"))),
        edgeAvailable);
  }

  private void stubNode(String bridgeType, int vlanAware, int mtu) {
    server.enqueueGet("/api2/json/nodes", "[{\"node\":\"pve1\",\"status\":\"online\"}]");
    server.enqueueGet(
        "/api2/json/nodes/pve1/network",
        "[{\"iface\":\"vmbr0\",\"type\":\""
            + bridgeType
            + "\",\"active\":1,\"bridge_vlan_aware\":"
            + vlanAware
            + ",\"mtu\":"
            + mtu
            + "},"
            + "{\"iface\":\"enp1s0\",\"type\":\"eth\",\"active\":1,\"mtu\":"
            + mtu
            + "},"
            + "{\"iface\":\"enp2s0\",\"type\":\"eth\",\"active\":1,\"mtu\":"
            + mtu
            + "}]");
    server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/options", "{\"enable\":1}");
    server.enqueueGet(
        "/api2/json/access/permissions",
        "{\"/\":{\"Sys.Audit\":1,\"SDN.Audit\":1,\"SDN.Allocate\":1,\"VM.Config.Network\":1,"
            + "\"VM.Config.Options\":1,\"Sys.Modify\":1}}");
  }

  private SubnetSpec spec(String bridgeType, String addressService, Integer vlan) {
    return new SubnetSpec(
        SUBNET,
        "lab",
        "10.20.0.0/24",
        "10.20.0.1",
        List.of(),
        "vmbr0",
        "VLAN",
        PROVIDER,
        UUID.randomUUID(),
        Map.of(
            "schemaVersion",
            1,
            "realizationMode",
            "BRIDGE_VLAN",
            "bridge",
            "vmbr0",
            "bridgeType",
            bridgeType,
            "vlanPool",
            Map.of("start", 100, "end", 399),
            "mtu",
            1500,
            "addressService",
            addressService),
        List.of("pve1"),
        vlan);
  }

  @Test
  void linuxBridgeResolvesToBridgePlusTagWithoutHostChanges() {
    server = new MockPveServer();
    try {
      stubNode("bridge", 1, 1500);
      String handle = provisioner(true).provision(spec("LINUX", "EXTERNAL", 120));
      var decoded = SubnetProviderHandleCodec.decode(handle, PROVIDER);
      assertEquals("BRIDGE_VLAN", decoded.mode());
      assertEquals("vmbr0", decoded.bridge());
      assertEquals(120, decoded.vlan());
      assertNull(decoded.vnet());
      ResolvedNicAttachment nic =
          provisioner(true)
              .resolve(
                  new NicAttachmentRef(SUBNET, "10.20.0.0/24", handle, "vmbr0", "VLAN", List.of()));
      assertEquals(ResolvedNicAttachment.AttachmentType.BRIDGE, nic.attachmentType());
      assertEquals("vmbr0", nic.bridgeName());
      assertEquals(120, nic.vlanTag());
      assertEquals(0, server.countRequests("POST", "/api2/json/nodes/pve1/network"));
      assertEquals(0, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void ovsBridgeResolvesToTheSameAttachmentShape() {
    server = new MockPveServer();
    try {
      stubNode("OVSBridge", 1, 1500);
      String handle = provisioner(true).provision(spec("OVS", "NONE", 200));
      ResolvedNicAttachment nic =
          provisioner(true)
              .resolve(
                  new NicAttachmentRef(SUBNET, "10.20.0.0/24", handle, "vmbr0", "VLAN", List.of()));
      assertEquals("vmbr0", nic.bridgeName());
      assertEquals(200, nic.vlanTag());
      assertEquals(0, server.countRequests("POST", "/api2/json/nodes/pve1/network"));
    } finally {
      server.close();
    }
  }

  @Test
  void accessPortFailsClearly() {
    server = new MockPveServer();
    try {
      stubNode("bridge", 0, 1500);
      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class,
              () -> provisioner(true).provision(spec("LINUX", "EXTERNAL", 120)));
      assertTrue(failure.getMessage().contains("access port"));
    } finally {
      server.close();
    }
  }

  @Test
  void missingDhcpFailsClosed() {
    server = new MockPveServer();
    try {
      stubNode("bridge", 1, 1500);
      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class,
              () -> provisioner(null).provision(spec("LINUX", "EDGE_DHCP", 120)));
      assertTrue(failure.getMessage().contains("DHCP"));
    } finally {
      server.close();
    }
  }

  @Test
  void lowBridgeMtuFails() {
    server = new MockPveServer();
    try {
      stubNode("bridge", 1, 1400);
      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class,
              () -> provisioner(true).provision(spec("LINUX", "EXTERNAL", 120)));
      assertTrue(failure.getMessage().contains("MTU"));
    } finally {
      server.close();
    }
  }
}
