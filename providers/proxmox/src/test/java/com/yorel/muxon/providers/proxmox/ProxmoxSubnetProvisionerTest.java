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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Runs the subnet lifecycle against {@link FakePveSdn}, which answers like a real cluster. */
class ProxmoxSubnetProvisionerTest {

  private static final Supplier<ExclusiveWork.Claim> APPLIES =
      () -> ExclusiveWork.withinProcess().tryClaim("sdn").orElseThrow();

  private static final String ZONE = FakePveSdn.ZONE;
  private static final UUID PROVIDER = UUID.randomUUID();
  private static final UUID VPC = UUID.randomUUID();
  private static final UUID SUBNET = UUID.randomUUID();
  private static final String VNET = ProxmoxVnetNaming.vnetForSubnet(SUBNET);
  private static final String ALIAS = ProxmoxSubnetOwnership.aliasFor(PROVIDER, VPC, SUBNET);
  private static final String SECTION = ZONE + "-10.20.0.0-24";
  private static final String APPLY = "PUT /cluster/sdn";

  private FakePveSdn cluster;

  @AfterEach
  void stop() {
    if (cluster != null) {
      cluster.close();
    }
  }

  private ProxmoxSubnetProvisioner on(String zoneType) {
    cluster = new FakePveSdn(zoneType);
    ProxmoxApiClient client = new ProxmoxApiClient(cluster.baseUrl(), Map.of("apiToken", "t"));
    return new ProxmoxSubnetProvisioner(
        new ProxmoxSdnAdmin(client),
        new ProxmoxNetworkDiscovery(client),
        new ProxmoxTaskPoller(client, Duration.ofMillis(1), duration -> {}),
        new ProxmoxSdnApplyCoordinator(APPLIES),
        Duration.ofSeconds(10),
        Duration.ofMillis(200),
        Duration.ofMillis(1),
        duration -> Thread.sleep(1));
  }

  private static SubnetSpec spec(String zoneType) {
    return spec(zoneType, ZONE, SUBNET);
  }

  private static SubnetSpec spec(String zoneType, String zone, UUID subnetId) {
    return new SubnetSpec(
        subnetId,
        "web",
        "10.20.0.0/24",
        "10.20.0.1",
        List.of("10.20.0.2", "10.20.0.3"),
        zone,
        "VXLAN",
        PROVIDER,
        VPC,
        Map.of(
            "schemaVersion",
            1,
            "realizationMode",
            "SDN",
            "zoneId",
            zone,
            "zoneType",
            zoneType,
            "underlayBridge",
            "vmbr0",
            "mtu",
            1450,
            "addressService",
            zoneType.equals("simple") ? "PROXMOX_DHCP" : "NONE",
            "manageZone",
            false),
        List.of(),
        null);
  }

  private static NetworkProviderException refused(Runnable call, ProviderErrorCategory category) {
    NetworkProviderException failure = assertThrows(NetworkProviderException.class, call::run);
    assertEquals(category, failure.getCategory(), failure.getMessage());
    return failure;
  }

  @Test
  void aVxlanSubnetGetsItsOwnTagAndIsUsedByVms() {
    String handle = on("vxlan").provisionSubnet(spec("vxlan"));

    Map<String, Object> vnet = cluster.vnets.get(VNET);
    int tag = (Integer) vnet.get("tag");
    assertTrue(tag >= 1_000_000 && tag <= 16_777_215, "tag " + tag);
    assertEquals(ALIAS, vnet.get("alias"));
    assertTrue(cluster.subnets.isEmpty(), "a vxlan zone does not use subnet objects");
    cluster.nodes.forEach(node -> assertTrue(cluster.appliedOn(node).contains(VNET)));

    SubnetProviderHandle decoded = SubnetProviderHandleCodec.decode(handle, PROVIDER);
    assertEquals("SDN", decoded.mode());
    assertEquals(ZONE, decoded.zone());
    assertEquals(VNET, decoded.vnet());
    assertEquals(SUBNET, decoded.subnetId());
    assertNull(decoded.subnet());

    ResolvedNicAttachment nic =
        new ProxmoxNetworkProvider(cluster.baseUrl(), Map.of("apiToken", "t"))
            .resolveNicAttachment(
                new NicAttachmentRef(SUBNET, "10.20.0.0/24", handle, ZONE, "VXLAN", List.of()))
            .join();
    assertEquals("virtio,bridge=" + VNET + ",firewall=1", ProxmoxNicRenderer.render(nic));
  }

  @Test
  void twoVpcsCanUseTheSameRangeInOneVxlanZone() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    UUID second = UUID.randomUUID();

    provisioner.provisionSubnet(spec("vxlan"));
    provisioner.provisionSubnet(spec("vxlan", ZONE, second));

    assertNotEquals(
        cluster.vnets.get(VNET).get("tag"),
        cluster.vnets.get(ProxmoxVnetNaming.vnetForSubnet(second)).get("tag"));
  }

  @Test
  void aTagTakenByAConcurrentWriterIsReplaced() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    int first = ProxmoxSubnetProvisioner.freeTag(SUBNET, Set.of());
    cluster.beforeNextVnet = () -> cluster.addVnet("other", first, "someone else");

    provisioner.provisionSubnet(spec("vxlan"));

    int tag = (Integer) cluster.vnets.get(VNET).get("tag");
    assertEquals(ProxmoxSubnetProvisioner.freeTag(SUBNET, Set.of(first)), tag);
    assertEquals(2, cluster.count("POST /cluster/sdn/vnets"));
  }

  @Test
  void tagsStayInRangeWhenTheSearchWrapsAround() {
    int lastTag = ProxmoxSubnetProvisioner.FIRST_TAG + ProxmoxSubnetProvisioner.TAG_COUNT - 1;
    UUID last = new UUID(0, ProxmoxSubnetProvisioner.TAG_COUNT - 1);
    assertEquals(lastTag, ProxmoxSubnetProvisioner.freeTag(last, Set.of()));
    assertEquals(
        ProxmoxSubnetProvisioner.FIRST_TAG,
        ProxmoxSubnetProvisioner.freeTag(last, Set.of(lastTag)));
  }

  @Test
  void aSimpleZoneGetsASubnetWithGatewayAndDhcp() {
    String handle = on("simple").provisionSubnet(spec("simple"));

    assertNull(cluster.vnets.get(VNET).get("tag"));
    Map<String, Object> subnet = cluster.subnets.get(SECTION);
    assertEquals("10.20.0.1", subnet.get("gateway"));
    assertEquals("10.20.0.2", subnet.get("dhcp-dns-server"));
    assertEquals(0, subnet.get("snat"));
    assertEquals(
        List.of(Map.of("start-address", "10.20.0.2", "end-address", "10.20.0.254")),
        subnet.get("dhcp-range"));
    assertEquals(SECTION, SubnetProviderHandleCodec.decode(handle, PROVIDER).subnet());
  }

  @Test
  void aRangeThatIsTakenInASimpleZoneIsExplained() {
    ProxmoxSubnetProvisioner provisioner = on("simple");
    provisioner.provisionSubnet(spec("simple"));

    NetworkProviderException failure =
        refused(
            () -> provisioner.provisionSubnet(spec("simple", ZONE, UUID.randomUUID())),
            ProviderErrorCategory.CONFLICT);
    assertTrue(failure.getMessage().contains("10.20.0.0/24"), failure.getMessage());
  }

  @Test
  void aRetryAfterALostAnswerReturnsTheSameHandle() {
    for (String zoneType : List.of("simple", "vxlan")) {
      ProxmoxSubnetProvisioner provisioner = on(zoneType);
      String first = provisioner.provisionSubnet(spec(zoneType));
      Map<String, Object> vnet = Map.copyOf(cluster.vnets.get(VNET));

      assertEquals(first, provisioner.provisionSubnet(spec(zoneType)));

      assertEquals(vnet, cluster.vnets.get(VNET));
      assertEquals(1, cluster.count("POST /cluster/sdn/vnets"));
      assertEquals(0, cluster.count("PUT /cluster/sdn/vnets/" + VNET));
      assertTrue(cluster.requests.stream().noneMatch(r -> r.startsWith("PUT") && !r.equals(APPLY)));
      cluster.close();
    }
  }

  @Test
  void changedZoneAndGatewayAreRepaired() {
    ProxmoxSubnetProvisioner provisioner = on("simple");
    provisioner.provisionSubnet(spec("simple"));
    cluster.vnets.get(VNET).put("zone", "other");
    cluster.subnets.get(SECTION).put("gateway", "10.20.0.99");

    provisioner.provisionSubnet(spec("simple"));

    assertEquals(ZONE, cluster.vnets.get(VNET).get("zone"));
    assertEquals("10.20.0.1", cluster.subnets.get(SECTION).get("gateway"));
  }

  @Test
  void aRepairKeepsTheTag() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    cluster.addVnet(VNET, 4242, ALIAS);
    cluster.vnets.get(VNET).put("zone", "other");

    provisioner.provisionSubnet(spec("vxlan"));

    assertEquals(4242, cluster.vnets.get(VNET).get("tag"));
    assertEquals(ZONE, cluster.vnets.get(VNET).get("zone"));
  }

  @Test
  void successNeedsEveryNode() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    cluster.stuckNodes.add("pve2");

    ProxmoxApiException failure =
        assertThrows(ProxmoxApiException.class, () -> provisioner.provisionSubnet(spec("vxlan")));

    assertEquals(ProxmoxApiException.Kind.TIMEOUT, failure.kind());
    assertTrue(failure.getMessage().contains("pve2 (not present)"), failure.getMessage());
    assertFalse(failure.getMessage().contains("pve1"), failure.getMessage());
  }

  @Test
  void aVlanZoneIsRefusedWithAWayOut() {
    ProxmoxSubnetProvisioner provisioner = on("vlan");
    NetworkProviderException failure =
        refused(() -> provisioner.provisionSubnet(spec("vlan")), ProviderErrorCategory.UNSUPPORTED);
    assertTrue(failure.getMessage().contains("BRIDGE_VLAN"));
    assertTrue(cluster.vnets.isEmpty());
  }

  @Test
  void aVnetOfSomeoneElseIsNeverAdopted() {
    String foreign =
        ProxmoxSubnetOwnership.aliasFor(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    for (String alias : new String[] {foreign, null}) {
      ProxmoxSubnetProvisioner provisioner = on("vxlan");
      cluster.addVnet(VNET, 77, alias);

      refused(() -> provisioner.provisionSubnet(spec("vxlan")), ProviderErrorCategory.CONFLICT);

      assertEquals(0, cluster.count("POST /cluster/sdn/vnets"));
      assertEquals(0, cluster.count(APPLY));
      cluster.close();
    }
  }

  @Test
  void aMissingZoneIsRefused() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    NetworkProviderException failure =
        refused(
            () -> provisioner.provisionSubnet(spec("vxlan", "nozone", SUBNET)),
            ProviderErrorCategory.INVALID_CONFIGURATION);
    assertTrue(failure.getMessage().contains("does not exist"));
  }

  @Test
  void evpnIsRefusedInTheConfigurationAndInTheCluster() {
    ProxmoxSubnetProvisioner provisioner = on("evpn");
    FabricConfigException config =
        assertThrows(FabricConfigException.class, () -> provisioner.provisionSubnet(spec("evpn")));
    assertTrue(config.getMessage().contains("Enterprise"));
    assertTrue(cluster.requests.isEmpty());

    NetworkProviderException live =
        refused(
            () -> provisioner.provisionSubnet(spec("vxlan")),
            ProviderErrorCategory.INVALID_CONFIGURATION);
    assertTrue(live.getMessage().contains("Enterprise"));
  }

  @Test
  void aZoneOfAnotherTypeIsRefused() {
    ProxmoxSubnetProvisioner provisioner = on("simple");
    NetworkProviderException failure =
        refused(
            () -> provisioner.provisionSubnet(spec("vxlan")),
            ProviderErrorCategory.INVALID_CONFIGURATION);
    assertTrue(failure.getMessage().contains("type mismatch"));
  }

  @Test
  void deleteRemovesTheNetworkFromEveryNode() {
    for (String zoneType : List.of("simple", "vxlan")) {
      ProxmoxSubnetProvisioner provisioner = on(zoneType);
      String handle = provisioner.provisionSubnet(spec(zoneType));

      provisioner.deleteSubnet(handle, PROVIDER);

      assertTrue(cluster.vnets.isEmpty());
      assertTrue(cluster.subnets.isEmpty());
      cluster.nodes.forEach(node -> assertTrue(cluster.appliedOn(node).isEmpty()));

      long applies = cluster.count(APPLY);
      provisioner.deleteSubnet(handle, PROVIDER);
      assertEquals(applies, cluster.count(APPLY), "a repeated delete changes nothing");
      cluster.close();
    }
  }

  @Test
  void deleteIsFinishedAfterAnApplyThatDidNotReachANode() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    String handle = provisioner.provisionSubnet(spec("vxlan"));
    cluster.stuckNodes.add("pve2");

    ProxmoxApiException failure =
        assertThrows(ProxmoxApiException.class, () -> provisioner.deleteSubnet(handle, PROVIDER));
    assertTrue(failure.getMessage().contains("[pve2]"), failure.getMessage());

    cluster.stuckNodes.clear();
    provisioner.deleteSubnet(handle, PROVIDER);
    assertTrue(cluster.appliedOn("pve2").isEmpty());
  }

  @Test
  void aFailedCreateCanBeCleanedUpWithoutAHandle() {
    for (String zoneType : List.of("simple", "vxlan")) {
      ProxmoxSubnetProvisioner provisioner = on(zoneType);
      cluster.stuckNodes.add("pve2");
      assertThrows(ProxmoxApiException.class, () -> provisioner.provisionSubnet(spec(zoneType)));
      assertTrue(cluster.vnets.containsKey(VNET));
      cluster.stuckNodes.clear();

      provisioner.deleteUnfinishedSubnet(spec(zoneType));

      assertTrue(cluster.vnets.isEmpty());
      assertTrue(cluster.subnets.isEmpty());
      cluster.nodes.forEach(node -> assertTrue(cluster.appliedOn(node).isEmpty()));

      long applies = cluster.count(APPLY);
      provisioner.deleteUnfinishedSubnet(spec(zoneType));
      assertEquals(applies, cluster.count(APPLY), "nothing is left to delete");
      cluster.close();
    }
  }

  @Test
  void cleanupLeavesTheVnetOfSomeoneElseAlone() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    cluster.addVnet(VNET, 77, "someone else");

    provisioner.deleteUnfinishedSubnet(spec("vxlan"));

    assertTrue(cluster.vnets.containsKey(VNET));
    assertEquals(0, cluster.count(APPLY));
  }

  @Test
  void deleteLeavesTheVnetOfSomeoneElseAlone() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    String handle = provisioner.provisionSubnet(spec("vxlan"));
    cluster.vnets.get(VNET).put("alias", "someone else");
    long applies = cluster.count(APPLY);

    refused(() -> provisioner.deleteSubnet(handle, PROVIDER), ProviderErrorCategory.CONFLICT);

    assertTrue(cluster.vnets.containsKey(VNET));
    assertEquals(applies, cluster.count(APPLY));
  }

  @Test
  void deleteRefusesAVnetWithOtherSubnets() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    String handle = provisioner.provisionSubnet(spec("vxlan"));
    cluster.subnets.put("extra", Map.of("vnet", VNET, "subnet", "extra", "cidr", "10.9.0.0/24"));

    NetworkProviderException failure =
        refused(() -> provisioner.deleteSubnet(handle, PROVIDER), ProviderErrorCategory.CONFLICT);

    assertTrue(failure.getMessage().contains("[extra]"));
    assertTrue(cluster.vnets.containsKey(VNET));
  }

  @Test
  void deleteRefusesAHandleWithoutASubnetId() {
    ProxmoxSubnetProvisioner provisioner = on("vxlan");
    String legacy =
        SubnetProviderHandleCodec.encode(PROVIDER, "SDN", ZONE, VNET, SECTION, VNET, null);

    refused(
        () -> provisioner.deleteSubnet(legacy, PROVIDER),
        ProviderErrorCategory.INVALID_CONFIGURATION);
    assertTrue(cluster.requests.isEmpty());
  }
}
