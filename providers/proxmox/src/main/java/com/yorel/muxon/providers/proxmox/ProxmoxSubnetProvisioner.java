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
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
   * the VNet is visible on every eligible node.
   */
  public String provisionSubnet(SubnetSpec spec) {
    FabricNetworkConfig.Sdn config = requireSdnConfig(spec);
    String zoneId = config.zoneId();
    String vnet = ProxmoxVnetNaming.vnetForSubnet(spec.subnetId());
    String alias =
        ProxmoxSubnetOwnership.aliasFor(spec.providerId(), spec.vpcId(), spec.subnetId());

    long generation = coordinator.nextGeneration();
    SdnSubnetSpec desired = desiredSubnet(spec, config, vnet);
    ensureVnetOwned(config, zoneId, vnet, alias, spec.providerId(), spec.subnetId());
    String subnetSectionId = ensureSubnetConverged(desired);
    applyAndVerifyVisible(generation, vnet, eligibleNodes(spec));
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
    if (handle.zone() == null || handle.vnet() == null || handle.subnet() == null) {
      throw new NetworkProviderException(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "provider handle names no SDN segment (zone/vnet/subnet); "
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
    List<SdnSubnet> remaining = subnetsOnVnet(handle.vnet());
    List<String> foreign =
        remaining.stream().map(SdnSubnet::id).filter(id -> !handle.subnet().equals(id)).toList();
    if (!foreign.isEmpty()) {
      throw new NetworkProviderException(
          ProviderErrorCategory.CONFLICT,
          "VNet '"
              + handle.vnet()
              + "' still carries subnets not owned by this segment "
              + foreign
              + "; remove them first");
    }
    boolean ourRowPresent = remaining.stream().anyMatch(row -> handle.subnet().equals(row.id()));
    if (vnetRow == null && !ourRowPresent) {
      return;
    }
    if (ourRowPresent) {
      sdn.deleteSubnet(handle.subnet());
    }
    sdn.deleteVnet(handle.vnet());
    applyAndVerifyGone(generation, handle.vnet());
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
      sdn.createVnet(new SdnVnetSpec(vnet, zoneId, null, alias));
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

  private SdnSubnetSpec desiredSubnet(
      SubnetSpec spec, FabricNetworkConfig.Sdn config, String vnet) {
    List<String> dhcpRanges =
        "PROXMOX_DHCP".equalsIgnoreCase(config.addressService())
            ? ProxmoxDhcpRanges.forSubnet(spec.cidr(), spec.gatewayIp())
            : List.of();
    List<String> dns =
        spec.dnsServers() == null || spec.dnsServers().isEmpty()
            ? null
            : List.copyOf(spec.dnsServers());
    // North-south traffic is owned by the Muxon edge: the SDN subnet never SNATs itself.
    return new SdnSubnetSpec(spec.cidr(), vnet, spec.gatewayIp(), dhcpRanges, dns, false);
  }

  private String ensureSubnetConverged(SdnSubnetSpec desired) {
    SdnSubnet existing = findSubnetRow(desired.vnet(), desired.subnet());
    if (existing == null) {
      sdn.createSubnet(desired);
      existing = findSubnetRow(desired.vnet(), desired.subnet());
      if (existing == null) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.SERVER_ERROR,
            -1,
            "Proxmox SDN subnet create reported success but subnet is absent on re-list");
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
    if (desired.dnsServers() != null
        && listed.dnsServers() != null
        && !desired.dnsServers().equals(listed.dnsServers())) {
      return false;
    }
    if (desired.snat() != null && listed.snat() != null && !desired.snat().equals(listed.snat())) {
      return false;
    }
    return true;
  }

  private SdnSubnet findSubnetRow(String vnet, String cidr) {
    for (SdnSubnet row : sdn.listSubnets()) {
      if (vnet.equals(row.vnet()) && cidr.equals(row.subnet())) {
        return row;
      }
    }
    return null;
  }

  private List<SdnSubnet> subnetsOnVnet(String vnet) {
    List<SdnSubnet> rows = new ArrayList<>();
    for (SdnSubnet row : sdn.listSubnets()) {
      if (vnet.equals(row.vnet())) {
        rows.add(row);
      }
    }
    return List.copyOf(rows);
  }

  // ---- apply + convergence ----

  private List<String> eligibleNodes(SubnetSpec spec) {
    if (spec.eligibleNodeNames() != null && !spec.eligibleNodeNames().isEmpty()) {
      return List.copyOf(spec.eligibleNodeNames());
    }
    return discovery.listClusterNodes().stream()
        .filter(ProxmoxClusterState.ClusterNode::online)
        .map(ProxmoxClusterState.ClusterNode::name)
        .filter(name -> name != null && !name.isBlank())
        .toList();
  }

  private void applyAndVerifyVisible(long generation, String vnet, List<String> nodes) {
    try {
      coordinator.awaitApplied(
          generation,
          () -> {
            String upid = sdn.applySdn();
            poller.awaitOrThrow(ProxmoxSdnApplyCoordinator.nodeFromUpid(upid), upid, applyTimeout);
            awaitVisible(vnet, nodes);
            return null;
          });
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("SDN apply was interrupted for VNet '" + vnet + "'", e);
    }
  }

  private void applyAndVerifyGone(long generation, String vnet) {
    try {
      coordinator.awaitApplied(
          generation,
          () -> {
            String upid = sdn.applySdn();
            poller.awaitOrThrow(ProxmoxSdnApplyCoordinator.nodeFromUpid(upid), upid, applyTimeout);
            awaitGone(vnet);
            return null;
          });
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("SDN apply was interrupted for VNet '" + vnet + "'", e);
    }
  }

  private void awaitVisible(String vnet, List<String> nodes) {
    Instant deadline = Instant.now().plus(convergeTimeout);
    while (true) {
      List<String> missing = new ArrayList<>();
      for (String node : nodes) {
        if (!nodeShowsVnet(node, vnet)) {
          missing.add(node);
        }
      }
      if (missing.isEmpty()) {
        return;
      }
      if (!Instant.now().isBefore(deadline)) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "VNet '"
                + vnet
                + "' not visible on nodes "
                + missing
                + " after apply; refusing to report ACTIVE before visibility");
      }
      sleep();
    }
  }

  private void awaitGone(String vnet) {
    Instant deadline = Instant.now().plus(convergeTimeout);
    while (sdn.getVnet(vnet) != null) {
      if (!Instant.now().isBefore(deadline)) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.TIMEOUT,
            -1,
            "VNet '" + vnet + "' still listed after delete+apply; reconcile before retrying");
      }
      sleep();
    }
  }

  private boolean nodeShowsVnet(String node, String vnet) {
    try {
      return discovery.listNodeNetworks(node).stream().anyMatch(row -> vnet.equals(row.iface()));
    } catch (ProxmoxApiException e) {
      return false;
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
