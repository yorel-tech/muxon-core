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

import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterInspector.InspectionResult;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.ClusterNode;
import com.yorel.muxon.providers.proxmox.ProxmoxClusterState.PermissionVerdict;
import com.yorel.muxon.providers.proxmox.ProxmoxReadinessReport.NodeReadiness;
import com.yorel.muxon.providers.proxmox.ProxmoxRequiredPrivileges.CapabilityProbe;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure evaluator turning a parsed fabric config plus inspected cluster state into a readiness
 * report.
 *
 * <p>Every failure names the exact node, bridge/VLAN/zone, and field involved. Errors block
 * provisioning; warnings (single-uplink lab topology, unverifiable capabilities, deferred edge
 * checks) do not. No network I/O happens here — all observation is injected via {@link
 * ProxmoxClusterState}, which keeps the rules unit-testable against fixtures.
 */
public final class ProxmoxFabricReadiness {

  private static final int DEFAULT_MTU = 1500;

  /** VXLAN encapsulation overhead, mirroring the fabric-config codec. */
  public static final int VXLAN_OVERHEAD_BYTES = 50;

  /** Minimum tenant MTU behind an overlay, mirroring the fabric-config codec. */
  public static final int MIN_TENANT_MTU = 1350;

  /** Default tenant MTU assumed when the fabric config leaves MTU to the cluster. */
  public static final int DEFAULT_TENANT_MTU = 1500;

  private ProxmoxFabricReadiness() {}

  /**
   * Evaluates readiness.
   *
   * @param config parsed fabric config (SDN or bridge/VLAN)
   * @param eligibleNodeNames in-scope nodes; empty means every cluster member
   * @param inspection cluster state plus per-node inventory failures
   * @param edgeAvailable whether a reachable edge node exists; null defers edge-owned checks with a
   *     warning (subnet activation enforces them strictly)
   */
  public static ProxmoxReadinessReport evaluate(
      FabricNetworkConfig config,
      List<String> eligibleNodeNames,
      InspectionResult inspection,
      Boolean edgeAvailable) {
    if (config == null) {
      throw new IllegalArgumentException("FabricNetworkConfig is required");
    }
    if (inspection == null) {
      throw new IllegalArgumentException("InspectionResult is required");
    }
    Evaluator evaluator =
        new Evaluator(
            config,
            eligibleNodeNames == null ? List.of() : List.copyOf(eligibleNodeNames),
            inspection,
            edgeAvailable);
    return evaluator.evaluate();
  }

  private static final class Evaluator {
    private final FabricNetworkConfig config;
    private final List<String> eligible;
    private final InspectionResult inspection;
    private final Boolean edgeAvailable;
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final List<NodeReadiness> nodes = new ArrayList<>();
    private final boolean sdnMode;

    Evaluator(
        FabricNetworkConfig config,
        List<String> eligible,
        InspectionResult inspection,
        Boolean edgeAvailable) {
      this.config = config;
      this.eligible = eligible;
      this.inspection = inspection;
      this.edgeAvailable = edgeAvailable;
      this.sdnMode = config instanceof FabricNetworkConfig.Sdn;
    }

    ProxmoxReadinessReport evaluate() {
      List<ClusterNode> scope = scopeNodes();
      if (scope.isEmpty()) {
        errors.add("fabric has no eligible Proxmox nodes to validate");
        return ProxmoxReadinessReport.failed(errors, warnings, nodes);
      }
      if (sdnMode) {
        checkSdnZone();
      }
      for (ClusterNode node : scope) {
        checkNode(node);
      }
      checkFirewall();
      checkAddressService();
      checkCapabilities();
      if (errors.isEmpty()) {
        return ProxmoxReadinessReport.ok(warnings, nodes);
      }
      return ProxmoxReadinessReport.failed(errors, warnings, nodes);
    }

    private List<ClusterNode> scopeNodes() {
      List<ClusterNode> members = inspection.state().nodes();
      if (eligible.isEmpty()) {
        return members;
      }
      Set<String> wanted = new HashSet<>(eligible);
      List<ClusterNode> scoped = new ArrayList<>();
      for (ClusterNode node : members) {
        if (wanted.contains(node.name())) {
          scoped.add(node);
        }
      }
      for (String name : eligible) {
        if (scoped.stream().noneMatch(node -> node.name().equals(name))) {
          scoped.add(new ClusterNode(name, false));
        }
      }
      return List.copyOf(scoped);
    }

    private void checkSdnZone() {
      FabricNetworkConfig.Sdn sdn = (FabricNetworkConfig.Sdn) config;
      String observed = inspection.state().sdnZoneTypes().get(sdn.zoneId());
      if (observed == null && sdn.manageZone()) {
        warnings.add("SDN zone '" + sdn.zoneId() + "' is not there yet; Muxon creates it");
        return;
      }
      if (observed == null) {
        errors.add(
            "SDN zone '" + sdn.zoneId() + "' not found on the cluster; create it before attaching");
        return;
      }
      if ("evpn".equals(observed)) {
        errors.add(
            "SDN zone '"
                + sdn.zoneId()
                + "' is type evpn, which requires Enterprise BGP support and is not available in OSS");
        return;
      }
      if (!sdn.zoneType().equals(observed)) {
        errors.add(
            "SDN zone '"
                + sdn.zoneId()
                + "' is type '"
                + observed
                + "' but the fabric declares '"
                + sdn.zoneType()
                + "'");
      }
    }

    private void checkNode(ClusterNode node) {
      String inventoryError = inspection.nodeErrors().get(node.name());
      List<ProxmoxNodeNetwork> networks = inspection.state().nodeNetworks().get(node.name());
      if (!node.online() && networks == null) {
        nodes.add(new NodeReadiness(node.name(), false, false, "not a cluster member or offline"));
        errors.add("eligible node '" + node.name() + "' is not an online cluster member");
        return;
      }
      if (!node.online()) {
        nodes.add(new NodeReadiness(node.name(), false, false, "node is offline"));
        errors.add("eligible node '" + node.name() + "' is offline");
        return;
      }
      if (inventoryError != null || networks == null) {
        nodes.add(
            new NodeReadiness(
                node.name(),
                false,
                false,
                "interface inventory unreadable"
                    + (inventoryError == null ? "" : ": " + inventoryError)));
        errors.add(
            "interface inventory for node '"
                + node.name()
                + "' is unreadable; refusing to provision blind");
        return;
      }
      boolean nodeOk = true;
      if (sdnMode) {
        nodeOk &= checkUnderlayBridge(node, networks);
      } else {
        nodeOk &= checkFabricBridge(node, networks);
      }
      warnOnSingleUplink(node, networks);
      nodes.add(
          new NodeReadiness(
              node.name(), true, nodeOk, nodeOk ? "fabric attachments verified" : "see errors"));
    }

    private boolean checkUnderlayBridge(ClusterNode node, List<ProxmoxNodeNetwork> networks) {
      FabricNetworkConfig.Sdn sdn = (FabricNetworkConfig.Sdn) config;
      ProxmoxNodeNetwork bridge = findIface(networks, sdn.underlayBridge());
      if (bridge == null) {
        errors.add(
            "node '" + node.name() + "': underlay bridge '" + sdn.underlayBridge() + "' is absent");
        return false;
      }
      if (!bridge.active()) {
        errors.add(
            "node '"
                + node.name()
                + "': underlay bridge '"
                + sdn.underlayBridge()
                + "' exists but is inactive");
        return false;
      }
      if (!"vxlan".equals(sdn.zoneType())) {
        return true;
      }
      int observedMtu = underlayMtu(networks, bridge);
      int requiredUnderlay = sdn.mtu() != null ? sdn.mtu() : MIN_TENANT_MTU + VXLAN_OVERHEAD_BYTES;
      if (observedMtu < requiredUnderlay) {
        errors.add(
            "node '"
                + node.name()
                + "': underlay MTU "
                + observedMtu
                + " on '"
                + sdn.underlayBridge()
                + "' is below required "
                + requiredUnderlay
                + " for VXLAN");
        return false;
      }
      int tenantMtu = (sdn.mtu() != null ? sdn.mtu() : observedMtu) - VXLAN_OVERHEAD_BYTES;
      if (tenantMtu < MIN_TENANT_MTU) {
        errors.add(
            "node '"
                + node.name()
                + "': VXLAN tenant MTU would be "
                + tenantMtu
                + " (underlay "
                + observedMtu
                + " minus "
                + VXLAN_OVERHEAD_BYTES
                + " overhead), below minimum "
                + MIN_TENANT_MTU);
        return false;
      }
      return true;
    }

    private boolean checkFabricBridge(ClusterNode node, List<ProxmoxNodeNetwork> networks) {
      FabricNetworkConfig.BridgeVlan vlan = (FabricNetworkConfig.BridgeVlan) config;
      ProxmoxNodeNetwork bridge = findIface(networks, vlan.bridge());
      if (bridge == null) {
        errors.add("node '" + node.name() + "': fabric bridge '" + vlan.bridge() + "' is absent");
        return false;
      }
      boolean typeOk =
          "LINUX".equals(vlan.bridgeType())
              ? bridge.isBridge()
              : "ovsbridge".equalsIgnoreCase(bridge.type());
      if (!typeOk) {
        errors.add(
            "node '"
                + node.name()
                + "': fabric bridge '"
                + vlan.bridge()
                + "' has type '"
                + bridge.type()
                + "' but the fabric declares bridgeType '"
                + vlan.bridgeType()
                + "'");
        return false;
      }
      if (!bridge.active()) {
        errors.add(
            "node '"
                + node.name()
                + "': fabric bridge '"
                + vlan.bridge()
                + "' exists but is inactive");
        return false;
      }
      if (!bridge.vlanAware()) {
        errors.add(
            "node '"
                + node.name()
                + "': fabric bridge '"
                + vlan.bridge()
                + "' is not VLAN-aware (bridge_vlan_aware=0); it is an access port, not a trunk,"
                + " so tenant tags cannot be carried");
        return false;
      }
      if (vlan.mtu() != null) {
        int observed = bridge.mtu() == null ? DEFAULT_MTU : bridge.mtu();
        if (observed < vlan.mtu()) {
          errors.add(
              "node '"
                  + node.name()
                  + "': fabric bridge '"
                  + vlan.bridge()
                  + "' MTU "
                  + observed
                  + " is below the configured tenant MTU "
                  + vlan.mtu());
          return false;
        }
      }
      return true;
    }

    private void warnOnSingleUplink(ClusterNode node, List<ProxmoxNodeNetwork> networks) {
      List<String> uplinks = new ArrayList<>();
      for (ProxmoxNodeNetwork iface : networks) {
        if (iface.isPhysical() && iface.active()) {
          uplinks.add(iface.iface());
        }
      }
      if (uplinks.size() <= 1) {
        warnings.add(
            "node '"
                + node.name()
                + "' has "
                + (uplinks.isEmpty() ? "no" : "a single")
                + " active physical uplink"
                + (uplinks.isEmpty() ? "" : " (" + uplinks.get(0) + ")")
                + ": single-NIC lab profile — non-production, no traffic isolation or redundancy");
      }
    }

    private void checkFirewall() {
      Boolean enabled = inspection.state().clusterFirewallEnabled();
      if (enabled == null) {
        errors.add(
            "cluster firewall state is unreadable at /cluster/firewall/options;"
                + " security-group enforcement cannot be verified");
      } else if (!enabled) {
        errors.add(
            "cluster firewall is disabled (enable=0 at /cluster/firewall/options);"
                + " enable it — security groups cannot be enforced while it is off");
      }
    }

    private void checkAddressService() {
      String service = config.addressService();
      if (sdnMode) {
        String zoneType = ((FabricNetworkConfig.Sdn) config).zoneType();
        if ("PROXMOX_DHCP".equals(service)) {
          if (!"simple".equals(zoneType)) {
            errors.add(
                "Proxmox serves DHCP only in simple SDN zones, not in "
                    + zoneType
                    + " zones; use EXTERNAL or NONE");
          }
          return;
        }
        if ("EDGE_DHCP".equals(service)) {
          checkEdgeOwnership("SDN subnet with EDGE_DHCP address service");
        }
        return;
      }
      switch (service) {
        case "PROXMOX_DHCP" ->
            errors.add(
                "bridge/VLAN fabrics cannot use PROXMOX_DHCP address service:"
                    + " Proxmox DHCP is only served for SDN subnets;"
                    + " use EDGE_DHCP or EXTERNAL");
        case "EDGE_DHCP" -> checkEdgeOwnership("bridge/VLAN subnet with EDGE_DHCP address service");
        default -> {
          // EXTERNAL and NONE are explicit operator choices; subnets carry the requirement.
        }
      }
    }

    private void checkEdgeOwnership(String subject) {
      if (edgeAvailable == null) {
        warnings.add(
            subject
                + " requires a registered edge node; edge availability was not verified at fabric"
                + " scope and will be enforced at subnet activation");
      } else if (!edgeAvailable) {
        errors.add(subject + " requires a registered edge node, but none is available");
      }
    }

    private void checkCapabilities() {
      Map<String, PermissionVerdict> verdicts = inspection.state().permissionVerdicts();
      for (CapabilityProbe probe : ProxmoxRequiredPrivileges.PROBES) {
        if (probe.sdnOnly() && !sdnMode) {
          continue;
        }
        PermissionVerdict verdict = verdicts.getOrDefault(probe.id(), PermissionVerdict.UNKNOWN);
        switch (verdict) {
          case DENIED ->
              errors.add(
                  "credential lacks '"
                      + probe.privilege()
                      + "' on '"
                      + probe.path()
                      + "' required to "
                      + probe.operation()
                      + "; provisioning is refused before any mutation");
          case UNKNOWN ->
              warnings.add(
                  "could not verify '"
                      + probe.privilege()
                      + "' on '"
                      + probe.path()
                      + "' for "
                      + probe.operation()
                      + "; provisioning will fail closed at first use");
          case GRANTED -> {
            // Satisfied; nothing to report.
          }
          default -> throw new IllegalStateException("Unhandled permission verdict: " + verdict);
        }
      }
      warnOf("backups only", ProxmoxRequiredPrivileges.BACKUP_PROBES, verdicts);
      warnOf("devices only", ProxmoxRequiredPrivileges.DEVICE_PROBES, verdicts);
      warnOf("moving VMs only", ProxmoxRequiredPrivileges.MOVE_PROBES, verdicts);
    }

    private void warnOf(
        String feature, List<CapabilityProbe> probes, Map<String, PermissionVerdict> verdicts) {
      for (CapabilityProbe probe : probes) {
        if (verdicts.get(probe.id()) == PermissionVerdict.DENIED) {
          warnings.add(
              feature
                  + ": credential lacks '"
                  + probe.privilege()
                  + "' on '"
                  + probe.path()
                  + "' to "
                  + probe.operation()
                  + "; everything else works without it");
        }
      }
    }

    private ProxmoxNodeNetwork findIface(List<ProxmoxNodeNetwork> networks, String iface) {
      for (ProxmoxNodeNetwork network : networks) {
        if (iface.equals(network.iface())) {
          return network;
        }
      }
      return null;
    }
  }

  /** Proxmox reports an MTU only when it is configured. Otherwise Linux uses 1500. */
  static int underlayMtu(List<ProxmoxNodeNetwork> networks, ProxmoxNodeNetwork bridge) {
    Integer mtu = bridge.mtu();
    Map<String, ProxmoxNodeNetwork> byName = new HashMap<>();
    networks.forEach(
        network -> {
          if (network.iface() != null) {
            byName.put(network.iface(), network);
          }
        });
    List<String> carriers = new ArrayList<>(bridge.bridgePorts());
    carriers.addAll(bridge.slaves());
    for (String carrier : carriers) {
      ProxmoxNodeNetwork carrierIface = byName.get(carrier);
      if (carrierIface != null && carrierIface.mtu() != null) {
        mtu = mtu == null ? carrierIface.mtu() : Math.min(mtu, carrierIface.mtu());
      }
    }
    return mtu == null ? DEFAULT_MTU : mtu;
  }
}
