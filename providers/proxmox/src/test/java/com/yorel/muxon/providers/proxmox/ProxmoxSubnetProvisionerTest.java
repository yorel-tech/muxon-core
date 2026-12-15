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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.network.SubnetSpec;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * End-to-end SDN segment lifecycle against {@link MockPveServer}: create, adopt-on-retry, drift
 * update, collision refusal, zone validation, and guarded deletion.
 */
class ProxmoxSubnetProvisionerTest {

  private static final String ZONE = "mxzone1";
  private static final String UPID = "UPID:pve1:0001:2:sdnapply:root@pam:";
  private static final UUID PROVIDER = UUID.randomUUID();
  private static final UUID VPC = UUID.randomUUID();
  private static final UUID SUBNET = UUID.randomUUID();

  private MockPveServer server;

  private ProxmoxSubnetProvisioner provisioner() {
    ProxmoxApiClient client = new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"));
    return new ProxmoxSubnetProvisioner(
        new ProxmoxSdnAdmin(client),
        new ProxmoxNetworkDiscovery(client),
        new ProxmoxTaskPoller(client, Duration.ofMillis(1), duration -> {}),
        new ProxmoxSdnApplyCoordinator(),
        Duration.ofSeconds(10),
        Duration.ofSeconds(10),
        Duration.ofMillis(1),
        duration -> {});
  }

  private SubnetSpec spec(String zoneType) {
    return new SubnetSpec(
        SUBNET,
        "web",
        "10.20.0.0/24",
        "10.20.0.1",
        List.of("10.20.0.2"),
        ZONE,
        "VXLAN",
        PROVIDER,
        VPC,
        Map.of(
            "schemaVersion",
            1,
            "realizationMode",
            "SDN",
            "zoneId",
            ZONE,
            "zoneType",
            zoneType,
            "underlayBridge",
            "vmbr0",
            "mtu",
            1450,
            "addressService",
            "PROXMOX_DHCP",
            "manageZone",
            false),
        List.of("pve1"),
        null);
  }

  private String vnet() {
    return ProxmoxVnetNaming.vnetForSubnet(SUBNET);
  }

  private String alias() {
    return ProxmoxSubnetOwnership.aliasFor(PROVIDER, VPC, SUBNET);
  }

  private String sectionId() {
    return vnet() + "-10.20.0.0-24";
  }

  private String taskPath() {
    return "/api2/json/nodes/pve1/tasks/" + ProxmoxApiClient.encodeSegment(UPID) + "/status";
  }

  private void enqueueZone(String type) {
    server.enqueueGet(
        "/api2/json/cluster/sdn/zones", "[{\"zone\":\"" + ZONE + "\",\"type\":\"" + type + "\"}]");
  }

  private void enqueueApplyAndConverged() {
    server.enqueue("PUT", "/api2/json/cluster/sdn", 200, "{\"data\":\"" + UPID + "\"}");
    server.enqueue(
        "GET", taskPath(), 200, "{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"OK\"}}");
    server.enqueueGet(
        "/api2/json/nodes/pve1/network", "[{\"iface\":\"" + vnet() + "\",\"type\":\"bridge\"}]");
  }

  private String vnetRow(String zone, String alias) {
    return "[{\"vnet\":\"" + vnet() + "\",\"zone\":\"" + zone + "\",\"alias\":\"" + alias + "\"}]";
  }

  private String subnetRow(String gateway, String dhcp, String dns, String snat) {
    return "[{\"subnet\":\""
        + sectionId()
        + "\",\"vnet\":\""
        + vnet()
        + "\",\"gateway\":\""
        + gateway
        + "\",\"dhcp-range\":[\""
        + dhcp
        + "\"],"
        + "\"dns\":\""
        + dns
        + "\",\"snat\":\""
        + snat
        + "\"}]";
  }

  private String convergedSubnetRow() {
    return subnetRow("10.20.0.1", "10.20.0.2-10.20.0.254", "10.20.0.2", "0");
  }

  @Test
  void provisionCreatesVnetAndSubnetThenApplies() {
    server = new MockPveServer();
    try {
      enqueueZone("vxlan");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", "[]");
      server.enqueue("POST", "/api2/json/cluster/sdn/vnets", 200, "{\"data\":null}");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, alias()));
      server.enqueueGet("/api2/json/cluster/sdn/subnets", "[]");
      server.enqueue("POST", "/api2/json/cluster/sdn/subnets", 200, "{\"data\":null}");
      server.enqueueGet("/api2/json/cluster/sdn/subnets", convergedSubnetRow());
      enqueueApplyAndConverged();

      String handle = provisioner().provisionSubnet(spec("vxlan"));

      SubnetProviderHandle decoded = SubnetProviderHandleCodec.decode(handle, PROVIDER);
      assertEquals("SDN", decoded.mode());
      assertEquals(ZONE, decoded.zone());
      assertEquals(vnet(), decoded.vnet());
      assertEquals(sectionId(), decoded.subnet());
      assertEquals(vnet(), decoded.bridge());
      assertEquals(SUBNET, decoded.subnetId());
      String vnetBody = server.lastRequest("POST", "/api2/json/cluster/sdn/vnets").body();
      assertTrue(vnetBody.contains("alias="));
      assertTrue(vnetBody.contains("muxon"));
      String subnetBody = server.lastRequest("POST", "/api2/json/cluster/sdn/subnets").body();
      assertTrue(subnetBody.contains("dhcp-range=10.20.0.2-10.20.0.254"));
      assertTrue(subnetBody.contains("dns=10.20.0.2"));
      assertTrue(subnetBody.contains("snat=0"));
      assertEquals(1, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void lostSuccessRetryReturnsTheSameHandle() {
    server = new MockPveServer();
    try {
      // First attempt: full create flow (its apply response is "lost").
      enqueueZone("simple");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", "[]");
      server.enqueue("POST", "/api2/json/cluster/sdn/vnets", 200, "{\"data\":null}");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, alias()));
      server.enqueueGet("/api2/json/cluster/sdn/subnets", "[]");
      server.enqueue("POST", "/api2/json/cluster/sdn/subnets", 200, "{\"data\":null}");
      server.enqueueGet("/api2/json/cluster/sdn/subnets", convergedSubnetRow());
      enqueueApplyAndConverged();
      String first = provisioner().provisionSubnet(spec("simple"));

      // Retry after the lost success: everything is adopted, nothing is posted.
      enqueueZone("simple");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, alias()));
      server.enqueueGet("/api2/json/cluster/sdn/subnets", convergedSubnetRow());
      enqueueApplyAndConverged();
      String second = provisioner().provisionSubnet(spec("simple"));

      assertEquals(first, second);
      assertEquals(1, server.countRequests("POST", "/api2/json/cluster/sdn/vnets"));
      assertEquals(1, server.countRequests("POST", "/api2/json/cluster/sdn/subnets"));
      assertEquals(0, server.countRequests("PUT", "/api2/json/cluster/sdn/vnets/" + vnet()));
    } finally {
      server.close();
    }
  }

  @Test
  void driftedZoneAndGatewayAreUpdated() {
    server = new MockPveServer();
    try {
      enqueueZone("vlan");
      // Owned VNet that drifted to another zone: zone is repaired in place.
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow("other-zone", alias()));
      server.enqueue("PUT", "/api2/json/cluster/sdn/vnets/" + vnet(), 200, "{\"data\":null}");
      // Owned subnet row with a stale gateway: gateway is repaired in place.
      server.enqueueGet(
          "/api2/json/cluster/sdn/subnets",
          subnetRow("10.20.0.99", "10.20.0.2-10.20.0.254", "10.20.0.2", "0"));
      server.enqueue(
          "PUT", "/api2/json/cluster/sdn/subnets/" + sectionId(), 200, "{\"data\":null}");
      enqueueApplyAndConverged();

      String handle = provisioner().provisionSubnet(spec("vlan"));

      assertEquals(vnet(), SubnetProviderHandleCodec.decode(handle, PROVIDER).vnet());
      String vnetPut = server.lastRequest("PUT", "/api2/json/cluster/sdn/vnets/" + vnet()).body();
      assertTrue(vnetPut.contains("zone=" + ZONE));
      String subnetPut =
          server.lastRequest("PUT", "/api2/json/cluster/sdn/subnets/" + sectionId()).body();
      assertTrue(subnetPut.contains("gateway=10.20.0.1"));
    } finally {
      server.close();
    }
  }

  @Test
  void foreignVnetIsNeverAdopted() {
    server = new MockPveServer();
    try {
      enqueueZone("vxlan");
      String foreign =
          ProxmoxSubnetOwnership.aliasFor(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, foreign));

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().provisionSubnet(spec("vxlan")));
      assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
      assertEquals(0, server.countRequests("POST", "/api2/json/cluster/sdn/vnets"));
      assertEquals(0, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void unmanagedVnetIsNeverAdopted() {
    server = new MockPveServer();
    try {
      enqueueZone("vxlan");
      server.enqueueGet(
          "/api2/json/cluster/sdn/vnets",
          "[{\"vnet\":\"" + vnet() + "\",\"zone\":\"" + ZONE + "\"}]");

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().provisionSubnet(spec("vxlan")));
      assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
      assertTrue(failure.getMessage().contains("renamed or removed"));
    } finally {
      server.close();
    }
  }

  @Test
  void missingZoneFailsClosed() {
    server = new MockPveServer();
    try {
      server.enqueueGet("/api2/json/cluster/sdn/zones", "[]");

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().provisionSubnet(spec("vxlan")));
      assertEquals(ProviderErrorCategory.INVALID_CONFIGURATION, failure.getCategory());
      assertTrue(failure.getMessage().contains("does not exist"));
    } finally {
      server.close();
    }
  }

  @Test
  void evpnConfigIsRejectedAsEnterpriseOnly() {
    server = new MockPveServer();
    try {
      FabricConfigException failure =
          assertThrows(
              FabricConfigException.class, () -> provisioner().provisionSubnet(spec("evpn")));
      assertTrue(failure.getMessage().contains("Enterprise"));
      assertTrue(server.requests().isEmpty());
    } finally {
      server.close();
    }
  }

  @Test
  void evpnClusterZoneIsRejectedEvenWhenConfigAgrees() {
    server = new MockPveServer();
    try {
      enqueueZone("evpn");

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().provisionSubnet(spec("vxlan")));
      assertEquals(ProviderErrorCategory.INVALID_CONFIGURATION, failure.getCategory());
      assertTrue(failure.getMessage().contains("Enterprise"));
    } finally {
      server.close();
    }
  }

  @Test
  void zoneTypeMismatchIsRejected() {
    server = new MockPveServer();
    try {
      enqueueZone("simple");

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().provisionSubnet(spec("vxlan")));
      assertEquals(ProviderErrorCategory.INVALID_CONFIGURATION, failure.getCategory());
      assertTrue(failure.getMessage().contains("type mismatch"));
    } finally {
      server.close();
    }
  }

  @Test
  void deleteRemovesSubnetAndVnetThenApplies() {
    server = new MockPveServer();
    try {
      String handle =
          SubnetProviderHandleCodec.encode(
              PROVIDER, "SDN", ZONE, vnet(), sectionId(), vnet(), null, SUBNET);
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, alias()));
      server.enqueueGet("/api2/json/cluster/sdn/subnets", convergedSubnetRow());
      server.enqueue(
          "DELETE", "/api2/json/cluster/sdn/subnets/" + sectionId(), 200, "{\"data\":null}");
      server.enqueue("DELETE", "/api2/json/cluster/sdn/vnets/" + vnet(), 200, "{\"data\":null}");
      server.enqueue("PUT", "/api2/json/cluster/sdn", 200, "{\"data\":\"" + UPID + "\"}");
      server.enqueue(
          "GET", taskPath(), 200, "{\"data\":{\"status\":\"stopped\",\"exitstatus\":\"OK\"}}");
      server.enqueueGet("/api2/json/cluster/sdn/vnets", "[]");

      provisioner().deleteSubnet(handle, PROVIDER);

      assertEquals(1, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void deleteAbsentResourcesSucceedsWithoutMutations() {
    server = new MockPveServer();
    try {
      String handle =
          SubnetProviderHandleCodec.encode(
              PROVIDER, "SDN", ZONE, vnet(), sectionId(), vnet(), null, SUBNET);
      server.enqueueGet("/api2/json/cluster/sdn/vnets", "[]");
      server.enqueueGet("/api2/json/cluster/sdn/subnets", "[]");

      provisioner().deleteSubnet(handle, PROVIDER);

      assertEquals(
          0, server.countRequests("DELETE", "/api2/json/cluster/sdn/subnets/" + sectionId()));
      assertEquals(0, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void deleteForeignVnetIsLeftUntouched() {
    server = new MockPveServer();
    try {
      String handle =
          SubnetProviderHandleCodec.encode(
              PROVIDER, "SDN", ZONE, vnet(), sectionId(), vnet(), null, SUBNET);
      String foreign =
          ProxmoxSubnetOwnership.aliasFor(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, foreign));

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().deleteSubnet(handle, PROVIDER));
      assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
      assertEquals(0, server.countRequests("DELETE", "/api2/json/cluster/sdn/vnets/" + vnet()));
      assertEquals(0, server.countRequests("PUT", "/api2/json/cluster/sdn"));
    } finally {
      server.close();
    }
  }

  @Test
  void deleteRefusesVnetWithForeignSubnets() {
    server = new MockPveServer();
    try {
      String handle =
          SubnetProviderHandleCodec.encode(
              PROVIDER, "SDN", ZONE, vnet(), sectionId(), vnet(), null, SUBNET);
      server.enqueueGet("/api2/json/cluster/sdn/vnets", vnetRow(ZONE, alias()));
      server.enqueueGet(
          "/api2/json/cluster/sdn/subnets",
          "[{\"subnet\":\""
              + sectionId()
              + "\",\"vnet\":\""
              + vnet()
              + "\",\"gateway\":\"10.20.0.1\"},{\"subnet\":\""
              + vnet()
              + "-10.99.0.0-24\",\"vnet\":\""
              + vnet()
              + "\",\"gateway\":\"10.99.0.1\"}]");

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().deleteSubnet(handle, PROVIDER));
      assertEquals(ProviderErrorCategory.CONFLICT, failure.getCategory());
      assertTrue(failure.getMessage().contains("still carries subnets"));
      assertEquals(0, server.countRequests("DELETE", "/api2/json/cluster/sdn/vnets/" + vnet()));
    } finally {
      server.close();
    }
  }

  @Test
  void deleteRejectsHandleWithoutSubnetBinding() {
    server = new MockPveServer();
    try {
      String legacy =
          SubnetProviderHandleCodec.encode(
              PROVIDER, "SDN", ZONE, vnet(), sectionId(), vnet(), null);

      NetworkProviderException failure =
          assertThrows(
              NetworkProviderException.class, () -> provisioner().deleteSubnet(legacy, PROVIDER));
      assertEquals(ProviderErrorCategory.INVALID_CONFIGURATION, failure.getCategory());
      assertTrue(server.requests().isEmpty());
    } finally {
      server.close();
    }
  }
}
