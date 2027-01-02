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

import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfig.VlanPool;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterInspector.InspectionResult;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.ClusterNode;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.PermissionVerdict;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProxmoxFabricReadinessTest {

  private static final List<ProxmoxNodeNetwork> DUAL_UPLINK =
      List.of(
          new ProxmoxNodeNetwork(
              "enp1s0", "eth", true, List.of(), false, List.of(), null, null, 1500),
          new ProxmoxNodeNetwork(
              "enp2s0", "eth", true, List.of(), false, List.of(), null, null, 1500),
          new ProxmoxNodeNetwork(
              "vmbr0",
              "bridge",
              true,
              List.of("enp1s0", "enp2s0"),
              true,
              List.of(),
              null,
              null,
              1500));

  private static FabricNetworkConfig.BridgeVlan bridgeVlan(String addressService) {
    return new FabricNetworkConfig.BridgeVlan(
        "vmbr0", "LINUX", new VlanPool(100, 199), List.of(), 1500, addressService);
  }

  private static FabricNetworkConfig.Sdn sdn(String zoneType, Integer mtu, String addressService) {
    return new FabricNetworkConfig.Sdn("zone1", zoneType, "vmbr0", mtu, addressService, false);
  }

  private InspectionResult inspection(
      Map<String, List<ProxmoxNodeNetwork>> networks,
      Map<String, String> zoneTypes,
      Boolean firewall,
      PermissionVerdict verdict) {
    List<ClusterNode> nodes =
        networks.keySet().stream().sorted().map(name -> new ClusterNode(name, true)).toList();
    Map<String, PermissionVerdict> verdicts = new HashMap<>();
    for (ProxmoxRequiredPrivileges.CapabilityProbe probe : ProxmoxRequiredPrivileges.PROBES) {
      verdicts.put(probe.id(), verdict);
    }
    return new InspectionResult(
        new ProxmoxClusterState(nodes, networks, zoneTypes, firewall, verdicts), Map.of());
  }

  private Map<String, List<ProxmoxNodeNetwork>> twoNodes() {
    return Map.of("pve1", DUAL_UPLINK, "pve2", DUAL_UPLINK);
  }

  @Test
  void healthyBridgeVlanFabricIsUsable() {
    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
            true);

    assertTrue(report.usable());
    assertTrue(report.errors().isEmpty());
    assertEquals(2, report.nodes().size());
    assertTrue(report.nodes().stream().allMatch(n -> n.checked() && n.present()));
  }

  @Test
  void missingRightsForBackupsDevicesAndMovesOnlyWarn() {
    InspectionResult granted = inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED);
    Map<String, PermissionVerdict> verdicts = new HashMap<>(granted.state().permissionVerdicts());
    ProxmoxRequiredPrivileges.BACKUP_PROBES.forEach(
        probe -> verdicts.put(probe.id(), PermissionVerdict.DENIED));
    ProxmoxRequiredPrivileges.DEVICE_PROBES.forEach(
        probe -> verdicts.put(probe.id(), PermissionVerdict.DENIED));
    ProxmoxRequiredPrivileges.MOVE_PROBES.forEach(
        probe -> verdicts.put(probe.id(), PermissionVerdict.DENIED));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            new InspectionResult(
                new ProxmoxClusterState(
                    granted.state().nodes(), twoNodes(), Map.of(), true, verdicts),
                Map.of()),
            true);

    assertTrue(report.usable());
    assertEquals(3, report.warnings().stream().filter(w -> w.startsWith("backups only: ")).count());
    assertTrue(report.warnings().stream().anyMatch(w -> w.contains("'VM.Backup' on '/vms'")));
    assertEquals(4, report.warnings().stream().filter(w -> w.startsWith("devices only: ")).count());
    assertTrue(
        report.warnings().stream().anyMatch(w -> w.contains("'Mapping.Use' on '/mapping/pci'")));
    assertTrue(
        report.warnings().stream().anyMatch(w -> w.contains("'Mapping.Use' on '/mapping/usb'")));
    assertTrue(
        report.warnings().stream()
            .anyMatch(
                w -> w.startsWith("moving VMs only: ") && w.contains("'VM.Migrate' on '/vms'")));
  }

  @Test
  void missingBridgeNamesNodeAndBridge() {
    Map<String, List<ProxmoxNodeNetwork>> networks =
        Map.of("pve1", DUAL_UPLINK, "pve2", List.of(DUAL_UPLINK.get(0), DUAL_UPLINK.get(1)));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(networks, Map.of(), true, PermissionVerdict.GRANTED),
            true);

    assertFalse(report.usable());
    assertEquals(1, report.errors().size());
    assertTrue(report.errors().get(0).contains("pve2"));
    assertTrue(report.errors().get(0).contains("vmbr0"));
  }

  @Test
  void nonVlanAwareBridgeFailsWithField() {
    ProxmoxNodeNetwork flat =
        new ProxmoxNodeNetwork(
            "vmbr0", "bridge", true, List.of("enp1s0"), false, List.of(), null, null, 1500);
    Map<String, List<ProxmoxNodeNetwork>> networks =
        Map.of("pve1", List.of(DUAL_UPLINK.get(0), flat));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(networks, Map.of(), true, PermissionVerdict.GRANTED),
            true);

    assertFalse(report.usable());
    assertTrue(report.errors().get(0).contains("bridge_vlan_aware=0"));
  }

  @Test
  void wrongBridgeTypeFails() {
    ProxmoxNodeNetwork ovs =
        new ProxmoxNodeNetwork(
            "vmbr0", "OVSBridge", true, List.of(), true, List.of(), null, null, 1500);
    Map<String, List<ProxmoxNodeNetwork>> networks =
        Map.of("pve1", List.of(DUAL_UPLINK.get(0), DUAL_UPLINK.get(1), ovs));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(networks, Map.of(), true, PermissionVerdict.GRANTED),
            true);

    assertFalse(report.usable());
    assertTrue(report.errors().get(0).contains("bridgeType 'LINUX'"));
  }

  @Test
  void unsafeVxlanMtuIsRejected() {
    ProxmoxNodeNetwork jumboBridge =
        new ProxmoxNodeNetwork(
            "vmbr0", "bridge", true, List.of("enp1s0"), true, List.of(), null, null, 1400);
    ProxmoxNodeNetwork smallNic =
        new ProxmoxNodeNetwork(
            "enp1s0", "eth", true, List.of(), false, List.of(), null, null, 1400);
    Map<String, List<ProxmoxNodeNetwork>> networks = Map.of("pve1", List.of(smallNic, jumboBridge));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            sdn("vxlan", 1500, "PROXMOX_DHCP"),
            List.of(),
            inspection(networks, Map.of("zone1", "vxlan"), true, PermissionVerdict.GRANTED),
            null);

    assertFalse(report.usable());
    assertTrue(report.errors().stream().anyMatch(e -> e.contains("1400") && e.contains("1500")));
  }

  @Test
  void anMtuThatProxmoxDoesNotReportIs1500() {
    ProxmoxNodeNetwork bridge =
        new ProxmoxNodeNetwork(
            "vmbr0", "bridge", true, List.of("nic0"), true, List.of(), null, null, null);
    ProxmoxNodeNetwork nic =
        new ProxmoxNodeNetwork("nic0", "eth", true, List.of(), false, List.of(), null, null, null);
    Map<String, List<ProxmoxNodeNetwork>> networks = Map.of("pve1", List.of(nic, bridge));

    assertTrue(vxlanReadiness(networks, 1500, "NONE").usable());
    assertTrue(
        vxlanReadiness(networks, 9000, "NONE").errors().stream()
            .anyMatch(e -> e.contains("1500") && e.contains("9000")));
  }

  @Test
  void proxmoxDhcpNeedsASimpleZone() {
    assertTrue(
        vxlanReadiness(twoNodes(), null, "PROXMOX_DHCP").errors().stream()
            .anyMatch(e -> e.contains("only in simple SDN zones")));
  }

  private ProxmoxReadinessReport vxlanReadiness(
      Map<String, List<ProxmoxNodeNetwork>> networks, Integer mtu, String addressService) {
    return ProxmoxFabricReadiness.evaluate(
        sdn("vxlan", mtu, addressService),
        List.of(),
        inspection(networks, Map.of("zone1", "vxlan"), true, PermissionVerdict.GRANTED),
        null);
  }

  @Test
  void sdnZoneMismatchAndEvpnRejected() {
    ProxmoxReadinessReport mismatch =
        ProxmoxFabricReadiness.evaluate(
            sdn("vxlan", null, "PROXMOX_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of("zone1", "vlan"), true, PermissionVerdict.GRANTED),
            null);
    assertFalse(mismatch.usable());
    assertTrue(mismatch.errors().get(0).contains("declares 'vxlan'"));

    ProxmoxReadinessReport evpn =
        ProxmoxFabricReadiness.evaluate(
            sdn("vlan", null, "PROXMOX_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of("zone1", "evpn"), true, PermissionVerdict.GRANTED),
            null);
    assertFalse(evpn.usable());
    assertTrue(evpn.errors().get(0).contains("evpn"));
  }

  @Test
  void missingSdnZoneFails() {
    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            sdn("vxlan", null, "PROXMOX_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
            null);

    assertFalse(report.usable());
    assertTrue(report.errors().get(0).contains("zone1"));
  }

  @Test
  void disabledAndUnreadableFirewallFail() {
    ProxmoxReadinessReport disabled =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(twoNodes(), Map.of(), false, PermissionVerdict.GRANTED),
            true);
    assertFalse(disabled.usable());
    assertTrue(disabled.errors().get(0).contains("cluster firewall is disabled"));

    ProxmoxReadinessReport unreadable =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(twoNodes(), Map.of(), null, PermissionVerdict.GRANTED),
            true);
    assertFalse(unreadable.usable());
    assertTrue(unreadable.errors().get(0).contains("unreadable"));
  }

  @Test
  void deniedMutationCapabilitiesFailBeforeProvisioning() {
    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.DENIED),
            true);

    assertFalse(report.usable());
    assertTrue(report.errors().stream().anyMatch(e -> e.contains("VM.Config.Network")));
    assertTrue(report.errors().stream().anyMatch(e -> e.contains("Sys.Modify")));
    // Audit denials are reported too.
    assertTrue(report.errors().stream().anyMatch(e -> e.contains("Sys.Audit")));
  }

  @Test
  void unknownCapabilitiesWarnInsteadOfFailing() {
    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.UNKNOWN),
            true);

    assertTrue(report.usable());
    assertFalse(report.warnings().isEmpty());
    assertTrue(report.warnings().stream().anyMatch(w -> w.contains("VM.Config.Network")));
  }

  @Test
  void singleUplinkWarnsNonProduction() {
    List<ProxmoxNodeNetwork> single =
        List.of(
            new ProxmoxNodeNetwork(
                "enp1s0", "eth", true, List.of(), false, List.of(), null, null, 1500),
            new ProxmoxNodeNetwork(
                "vmbr0", "bridge", true, List.of("enp1s0"), true, List.of(), null, null, 1500));

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EXTERNAL"),
            List.of(),
            inspection(Map.of("mini1", single), Map.of(), true, PermissionVerdict.GRANTED),
            true);

    assertTrue(report.usable());
    assertTrue(
        report.warnings().stream()
            .anyMatch(w -> w.contains("mini1") && w.contains("non-production")));
  }

  @Test
  void bridgeModeRejectsProxmoxDhcpAndRequiresEdge() {
    ProxmoxReadinessReport dhcp =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("PROXMOX_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
            true);
    assertFalse(dhcp.usable());
    assertTrue(dhcp.errors().get(0).contains("PROXMOX_DHCP"));

    ProxmoxReadinessReport noEdge =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EDGE_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
            false);
    assertFalse(noEdge.usable());
    assertTrue(noEdge.errors().get(0).contains("edge"));

    ProxmoxReadinessReport deferred =
        ProxmoxFabricReadiness.evaluate(
            bridgeVlan("EDGE_DHCP"),
            List.of(),
            inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
            null);
    assertTrue(deferred.usable());
    assertTrue(deferred.warnings().stream().anyMatch(w -> w.contains("edge")));
  }

  @Test
  void singleNicLabProfilePassesWithNonProductionWarning() {
    List<ProxmoxNodeNetwork> trunk =
        List.of(
            new ProxmoxNodeNetwork(
                "enp1s0", "eth", true, List.of(), false, List.of(), null, null, 1500),
            new ProxmoxNodeNetwork(
                "vmbr0", "bridge", true, List.of("enp1s0"), true, List.of(), null, null, 1500));
    FabricNetworkConfig.BridgeVlan lab =
        new FabricNetworkConfig.BridgeVlan(
            "vmbr0", "LINUX", new VlanPool(100, 399), List.of(10, 20, 30, 40), 1500, "EXTERNAL");

    ProxmoxReadinessReport report =
        ProxmoxFabricReadiness.evaluate(
            lab,
            List.of(),
            inspection(
                Map.of("mini1", trunk, "mini2", trunk, "mini3", trunk),
                Map.of(),
                true,
                PermissionVerdict.GRANTED),
            true);

    assertTrue(report.usable());
    assertEquals(3, report.nodes().size());
    assertTrue(report.warnings().stream().filter(w -> w.contains("non-production")).count() >= 3);
  }

  @Test
  void nullInputsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ProxmoxFabricReadiness.evaluate(
                null,
                List.of(),
                inspection(twoNodes(), Map.of(), true, PermissionVerdict.GRANTED),
                true));
  }
}
