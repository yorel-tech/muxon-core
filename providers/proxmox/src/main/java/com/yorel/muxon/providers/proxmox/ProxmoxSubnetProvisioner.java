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

import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec;
import com.yorel.muxon.providers.network.SubnetProviderHandleCodec.SubnetProviderHandle;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnSubnet;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnSubnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnVnet;
import com.yorel.muxon.providers.proxmox.ProxmoxSdnAdmin.SdnVnetSpec;
import com.yorel.muxon.providers.proxmox.ProxmoxTaskPoller.Sleeper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/**
 * SDN segment lifecycle for one Proxmox cluster: idempotent VNet/subnet create-update, serialized
 * cluster apply with per-node convergence, and ownership-guarded deletion.
 *
 * <p>Trust model: the deterministic VNet name is only a lookup key. Every adopt, update, or delete
 * first proves ownership through the VNet alias comment ({@link ProxmoxSubnetOwnership}); same-name
 * foreign objects fail terminally and are never touched. Handles additionally bind the Muxon subnet
 * id ({@link SubnetProviderHandleCodec}). The operator-owned zone itself is never created or
 * mutated by this class.
 */
public final class ProxmoxSubnetProvisioner {

  /** First VXLAN tag that Muxon uses. Smaller tags stay free for networks of the operator. */
  static final int FIRST_TAG = 1_000_000;

  /** Number of VXLAN tags that Muxon uses. Proxmox accepts tags up to 16777215. */
  static final int TAG_COUNT = 15_000_000;

  private static final int MAX_TAG_ATTEMPTS = 5;

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final ProxmoxSdnAdmin sdn;
  private final ProxmoxNetworkDiscovery discovery;
  private final ProxmoxTaskPoller poller;
  private final ProxmoxSdnApplyCoordinator coordinator;
  private final Duration applyTimeout;
  private final Duration convergeTimeout;
  private final Duration convergePollInterval;
  private final Sleeper sleeper;

  public ProxmoxSubnetProvisioner(
      ProxmoxSdnAdmin sdn,
      ProxmoxNetworkDiscovery discovery,
      ProxmoxTaskPoller poller,
      ProxmoxSdnApplyCoordinator coordinator,
      Duration applyTimeout,
      Duration convergeTimeout,
      Duration convergePollInterval,
      Sleeper sleeper) {
    if (sdn == null || discovery == null || poller == null || coordinator == null) {
      throw new IllegalArgumentException("SDN admin, discovery, poller, coordinator are required");
    }
    this.sdn = sdn;
    this.discovery = discovery;
    this.poller = poller;
    this.coordinator = coordinator;
    this.applyTimeout = applyTimeout == null ? Duration.ofMinutes(5) : applyTimeout;
    this.convergeTimeout = convergeTimeout == null ? Duration.ofMinutes(3) : convergeTimeout;
    this.convergePollInterval =
        convergePollInterval == null ? Duration.ofSeconds(2) : convergePollInterval;
    this.sleeper = sleeper == null ? d -> Thread.sleep(d.toMillis()) : sleeper;
  }

  /**
   * Creates or converges the SDN segment for {@code spec} and returns the versioned provider
   * handle. Retries converge on the same handle (adopt-on-retry); success is reported only after
   * every eligible node reports the VNet as available.
   *
   * <p>Only simple zones get a Proxmox subnet object: there the hosts own the gateway address.
   * Other zones do not use the object, and Proxmox allows each CIDR only once per zone, so two VPCs
   * with the same range could not share the zone.
   */
  public String provisionSubnet(SubnetSpec spec) {
    FabricNetworkConfig.Sdn config = requireSdnConfig(spec);
    String zoneId = config.zoneId();
    String vnet = ProxmoxVnetNaming.vnetForSubnet(spec.subnetId());
    String alias =
        ProxmoxSubnetOwnership.aliasFor(spec.providerId(), spec.vpcId(), spec.subnetId());

    long generation = coordinator.nextGeneration();
    ensureVnetOwned(config, zoneId, vnet, alias, spec.providerId(), spec.subnetId());
    String subnetSectionId =
        "simple".equalsIgnoreCase(config.zoneType())
            ? ensureSubnetConverged(desiredSubnet(spec, config, vnet))
            : null;
    applyAndVerifyVisible(generation, zoneId, vnet, eligibleNodes(spec));
    return SubnetProviderHandleCodec.encode(
        spec.providerId(), "SDN", zoneId, vnet, subnetSectionId, vnet, null, spec.subnetId());
  }

  /**
   * Deletes the segment named by a versioned handle. Absent objects succeed; foreign-owned objects
   * fail terminally untouched; a VNet carrying foreign subnets is left in place with a dependency
   * diagnostic.
   */
  public void deleteSubnet(String providerHandle, UUID expectedProviderId) {
    SubnetProviderHandle handle =
        SubnetProviderHandleCodec.decode(providerHandle, expectedProviderId);
    if (!"SDN".equalsIgnoreCase(handle.mode())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "Proxmox SDN provisioner cannot delete a '" + handle.mode() + "' segment");
    }
    if (handle.zone() == null || handle.vnet() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "provider handle names no SDN segment (zone/vnet); "
              + "remove any provider objects manually and reconcile the subnet");
    }
    if (handle.subnetId() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "provider handle predates subnet binding and cannot prove VNet ownership; "
              + "remove the SDN subnet and VNet manually and reconcile the subnet");
    }

    long generation = coordinator.nextGeneration();
    SdnVnet vnetRow = sdn.getVnet(handle.vnet());
    if (vnetRow != null) {
      ProxmoxSubnetOwnership.requireOwned(
          handle.vnet(), vnetRow.alias(), handle.providerId(), handle.subnetId());
    }
    if (vnetRow == null) {
      // An earlier attempt may have stopped between the delete and the apply.
      if (discovery.sdnZoneTypes().containsKey(handle.zone())
          && !nodesShowing(handle.zone(), handle.vnet()).isEmpty()) {
        applyAndVerifyGone(generation, handle.zone(), handle.vnet());
      }
      return;
    }
    List<SdnSubnet> remaining = sdn.listSubnets(handle.vnet());
    List<String> foreign =
        remaining.stream().map(SdnSubnet::id).filter(id -> !id.equals(handle.subnet())).toList();
    if (!foreign.isEmpty()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.CONFLICT,
          "VNet '"
              + handle.vnet()
              + "' still carries subnets not owned by this segment "
              + foreign
              + "; remove them first");
    }
    if (!remaining.isEmpty()) {
      sdn.deleteSubnet(handle.vnet(), handle.subnet());
    }
    sdn.deleteVnet(handle.vnet());
    applyAndVerifyGone(generation, handle.zone(), handle.vnet());
  }

  /**
   * Deletes the segment of a subnet whose creation failed before a handle was stored. A same-name
   * VNet of someone else is left alone, because it may be the reason for the failure.
   */
  public void deleteUnfinishedSubnet(SubnetSpec spec) {
    String zone = spec.fabricNetworkExternalId();
    if (zone == null || zone.isBlank()) {
      return;
    }
    String vnet = ProxmoxVnetNaming.vnetForSubnet(spec.subnetId());
    SdnVnet row = sdn.getVnet(vnet);
    if (row != null
        && !ProxmoxSubnetOwnership.ownedBy(row.alias(), spec.providerId(), spec.subnetId())) {
      return;
    }
    SdnSubnet subnet = row == null ? null : findSubnetRow(vnet, spec.cidr());
    deleteSubnet(
        SubnetProviderHandleCodec.encode(
            spec.providerId(),
            "SDN",
            zone,
            vnet,
            subnet == null ? null : subnet.id(),
            vnet,
            null,
            spec.subnetId()),
        spec.providerId());
  }

  // ---- create path ----

  private FabricNetworkConfig.Sdn requireSdnConfig(SubnetSpec spec) {
    if (spec == null
        || spec.subnetId() == null
        || spec.cidr() == null
        || spec.providerId() == null
        || spec.vpcId() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "subnet spec is missing subnet, CIDR, provider, or VPC identity");
    }
    if (spec.fabricNetworkExternalId() == null || spec.fabricNetworkExternalId().isBlank()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "subnet "
              + spec.subnetId()
              + " names no fabric (SDN zone); "
              + "set the fabric network external id to the zone id");
    }
    Map<String, Object> raw = spec.fabricConfig() == null ? Map.of() : spec.fabricConfig();
    Object mode = raw.get("realizationMode");
    if (mode != null && !"SDN".equalsIgnoreCase(mode.toString().trim())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "Proxmox SDN provisioner does not serve realization mode '" + mode + "'");
    }
    final FabricNetworkConfig parsed;
    try {
      String json = MAPPER.writeValueAsString(raw);
      parsed = FabricNetworkConfigCodec.parse(json);
    } catch (FabricConfigException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "fabric config for subnet " + spec.subnetId() + " is not usable: " + e.getMessage());
    }
    if (!(parsed instanceof FabricNetworkConfig.Sdn sdn)) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "Proxmox SDN provisioner does not serve realization mode '"
              + parsed.realizationMode()
              + "'");
    }
    if (!spec.fabricNetworkExternalId().equals(sdn.zoneId())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "fabric external id '"
              + spec.fabricNetworkExternalId()
              + "' does not match the configured SDN zoneId '"
              + sdn.zoneId()
              + "'");
    }
    return sdn;
  }

  private void ensureVnetOwned(
      FabricNetworkConfig.Sdn config,
      String zoneId,
      String vnet,
      String alias,
      UUID providerId,
      UUID subnetId) {
    Map<String, String> zoneTypes = discovery.sdnZoneTypes();
    if (!zoneTypes.containsKey(zoneId)) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "SDN zone '"
              + zoneId
              + "' does not exist on the cluster; "
              + "the operator must create it before subnets can provision");
    }
    String actualType = zoneTypes.get(zoneId);
    if ("evpn".equalsIgnoreCase(actualType)) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "SDN zone '"
              + zoneId
              + "' is type EVPN, which requires Enterprise BGP "
              + "control-plane support and is not available in OSS");
    }
    if (actualType != null
        && config.zoneType() != null
        && !actualType.equalsIgnoreCase(config.zoneType())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "SDN zone '"
              + zoneId
              + "' type mismatch: cluster reports '"
              + actualType
              + "' but fabric config declares '"
              + config.zoneType()
              + "'");
    }
    SdnVnet existing = sdn.getVnet(vnet);
    if (existing == null) {
      createVnet(config, vnet, alias, subnetId);
      // A concurrent writer may have won the create race: never adopt without proof.
      existing = sdn.getVnet(vnet);
      if (existing == null) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.SERVER_ERROR,
            -1,
            "VNet '" + vnet + "' creation reported success but it is absent on re-list");
      }
    }
    ProxmoxSubnetOwnership.requireOwned(vnet, existing.alias(), providerId, subnetId);
    if (!zoneId.equals(existing.zone()) || !Objects.equals(alias, existing.alias())) {
      sdn.updateVnet(new SdnVnetSpec(vnet, zoneId, existing.tag(), alias));
    }
  }

  /**
   * Creates the VNet with the tag its zone needs. The VNet keeps the tag, so a retry finds it
   * there.
   */
  private void createVnet(
      FabricNetworkConfig.Sdn config, String vnet, String alias, UUID subnetId) {
    if ("simple".equalsIgnoreCase(config.zoneType())) {
      sdn.createVnet(new SdnVnetSpec(vnet, config.zoneId(), null, alias));
      return;
    }
    if (!"vxlan".equalsIgnoreCase(config.zoneType())) {
      throw new NetworkProviderException(
          ProviderErrorCategory.UNSUPPORTED,
          "SDN zone '"
              + config.zoneId()
              + "' of type "
              + config.zoneType()
              + " needs a VLAN tag for each network, which Muxon cannot choose; use a vxlan zone, or"
              + " realization mode BRIDGE_VLAN with a VLAN pool");
    }
    for (int attempt = 1; ; attempt++) {
      Set<Integer> used = new HashSet<>();
      sdn.listVnets().forEach(row -> used.add(row.tag()));
      try {
        sdn.createVnet(new SdnVnetSpec(vnet, config.zoneId(), freeTag(subnetId, used), alias));
        return;
      } catch (ProxmoxApiException e) {
        // Someone else took the tag after it was listed. Proxmox checks all zones.
        if (!e.isTagInUse() || attempt == MAX_TAG_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  /** The first free tag, starting at a place that depends on the subnet to avoid races. */
  static int freeTag(UUID subnetId, Set<Integer> used) {
    int start = Math.floorMod(subnetId.hashCode(), TAG_COUNT);
    for (int offset = 0; offset < TAG_COUNT; offset++) {
      int tag = FIRST_TAG + (start + offset) % TAG_COUNT;
      if (!used.contains(tag)) {
        return tag;
      }
    }
    throw new NetworkProviderException(
        ProviderErrorCategory.CONFLICT, "no free VXLAN tag is left in the cluster");
  }

  private SdnSubnetSpec desiredSubnet(
      SubnetSpec spec, FabricNetworkConfig.Sdn config, String vnet) {
    List<String> dhcpRanges =
        "PROXMOX_DHCP".equalsIgnoreCase(config.addressService())
            ? ProxmoxDhcpRanges.forSubnet(spec.cidr(), spec.gatewayIp())
            : List.of();
    // Proxmox takes the DNS server only as a DHCP option, and only one.
    String dns =
        dhcpRanges.isEmpty() || spec.dnsServers() == null || spec.dnsServers().isEmpty()
            ? null
            : spec.dnsServers().get(0);
    // North-south traffic is owned by the Muxon edge: the SDN subnet never SNATs itself.
    return new SdnSubnetSpec(spec.cidr(), vnet, spec.gatewayIp(), dhcpRanges, dns, false);
  }

  private String ensureSubnetConverged(SdnSubnetSpec desired) {
    SdnSubnet existing = findSubnetRow(desired.vnet(), desired.subnet());
    if (existing == null) {
      sdn.createSubnet(desired);
      existing = findSubnetRow(desired.vnet(), desired.subnet());
      if (existing == null) {
        // The create tolerates "already defined", which also covers another VNet of the zone.
        throw new NetworkProviderException(
            ProviderErrorCategory.CONFLICT,
            "another VNet in the SDN zone already uses "
                + desired.subnet()
                + "; a simple zone can hold each range only once");
      }
      return existing.id();
    }
    if (!subnetConverged(existing, desired)) {
      sdn.updateSubnet(existing.id(), desired);
    }
    return existing.id();
  }

  /** Visible for tests: drift comparison between a listed row and desired state. */
  static boolean subnetConverged(SdnSubnet listed, SdnSubnetSpec desired) {
    if (desired.gateway() != null
        && listed.gateway() != null
        && !desired.gateway().equals(listed.gateway())) {
      return false;
    }
    if (desired.dhcpRanges() != null
        && listed.dhcpRanges() != null
        && !desired.dhcpRanges().equals(listed.dhcpRanges())) {
      return false;
    }
    if (desired.dnsServer() != null
        && listed.dnsServer() != null
        && !desired.dnsServer().equals(listed.dnsServer())) {
      return false;
    }
    if (desired.snat() != null && listed.snat() != null && !desired.snat().equals(listed.snat())) {
      return false;
    }
    return true;
  }

  private SdnSubnet findSubnetRow(String vnet, String cidr) {
    for (SdnSubnet row : sdn.listSubnets(vnet)) {
      if (cidr.equals(row.subnet())) {
        return row;
      }
    }
    return null;
  }

  // ---- apply + convergence ----

  private List<String> eligibleNodes(SubnetSpec spec) {
    if (spec.eligibleNodeNames() != null && !spec.eligibleNodeNames().isEmpty()) {
      return List.copyOf(spec.eligibleNodeNames());
    }
    return onlineNodes();
  }

  private List<String> onlineNodes() {
    return discovery.listClusterNodes().stream()
        .filter(ProxmoxClusterState.ClusterNode::online)
        .map(ProxmoxClusterState.ClusterNode::name)
        .filter(name -> name != null && !name.isBlank())
        .toList();
  }

  private void applyAndVerifyVisible(
      long generation, String zone, String vnet, List<String> nodes) {
    try {
      coordinator.awaitApplied(
          generation,
          () -> {
            String upid = sdn.applySdn();
            poller.awaitOrThrow(ProxmoxSdnApplyCoordinator.nodeFromUpid(upid), upid, applyTimeout);
            awaitVisible(zone, vnet, nodes);
            return null;
          });
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("SDN apply was interrupted for VNet '" + vnet + "'", e);
    }
  }

  private void applyAndVerifyGone(long generation, String zone, String vnet) {
    try {
      coordinator.awaitApplied(
          generation,
          () -> {
            String upid = sdn.applySdn();
            poller.awaitOrThrow(ProxmoxSdnApplyCoordinator.nodeFromUpid(upid), upid, applyTimeout);
            awaitGone(zone, vnet);
            return null;
          });
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("SDN apply was interrupted for VNet '" + vnet + "'", e);
    }
  }

  /** The apply task only warns when a node fails to reload, so each node is asked. */
  private void awaitVisible(String zone, String vnet, List<String> nodes) {
    Instant deadline = Instant.now().plus(convergeTimeout);
    while (true) {
      List<String> missing = new ArrayList<>();
      for (String node : nodes) {
        String problem = problemOnNode(node, zone, vnet);
        if (problem != null) {
          missing.add(node + " (" + problem + ")");
        }
      }
      if (missing.isEmpty()) {
        return;
      }
      if (!Instant.now().isBefore(deadline)) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "VNet '" + vnet + "' is not available after the apply on nodes " + missing);
      }
      sleep();
    }
  }

  /** The cluster list drops the VNet before the apply, so only the nodes show that it is gone. */
  private void awaitGone(String zone, String vnet) {
    Instant deadline = Instant.now().plus(convergeTimeout);
    while (true) {
      List<String> remaining = nodesShowing(zone, vnet);
      if (remaining.isEmpty()) {
        return;
      }
      if (!Instant.now().isBefore(deadline)) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "VNet '" + vnet + "' is still present after delete and apply on nodes " + remaining);
      }
      sleep();
    }
  }

  private List<String> nodesShowing(String zone, String vnet) {
    return onlineNodes().stream()
        .filter(
            node ->
                discovery.listNodeVnets(node, zone).stream()
                    .anyMatch(row -> vnet.equals(row.vnet())))
        .toList();
  }

  /** Returns null when the VNet works on the node, or else the reason that the node gives. */
  private String problemOnNode(String node, String zone, String vnet) {
    try {
      for (ProxmoxNetworkDiscovery.NodeVnet row : discovery.listNodeVnets(node, zone)) {
        if (vnet.equals(row.vnet())) {
          return row.available() ? null : row.status() + ": " + row.message();
        }
      }
      return "not present";
    } catch (ProxmoxApiException e) {
      return e.getMessage();
    }
  }

  private void sleep() {
    try {
      sleeper.sleep(convergePollInterval);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.TIMEOUT, -1, "SDN convergence wait was interrupted");
    }
  }
}
