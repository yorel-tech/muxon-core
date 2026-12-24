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
package com.yorel.muxon.services;

import com.yorel.muxon.db.model.DatacenterNetworkCapabilitiesEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.TenantNetworkPolicyEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.model.VpcEntity.VpcStatus;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import com.yorel.muxon.db.repository.DatacenterNetworkCapabilitiesRepository;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantNetworkPolicyRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.providers.network.Ipv4;
import com.yorel.muxon.providers.network.VpnPeerId;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Site-to-site IPsec tunnels of a VPC. */
@Service
public class VpnTunnelsService {

  static final int MAX_REMOTE_CIDRS = 32;

  private static final Pattern PRE_SHARED_KEY = Pattern.compile("[!-~]{20,128}");

  private final VpnTunnelRepository tunnels;
  private final VpcRepository vpcs;
  private final SubnetRepository subnets;
  private final RouteTableRepository routeTables;
  private final RouteTableEntryRepository routeEntries;
  private final TenantNetworkPolicyRepository policies;
  private final DatacenterNetworkCapabilitiesRepository capabilities;
  private final GatewaysService gateways;
  private final EdgeReconcileTriggers triggers;

  public VpnTunnelsService(
      VpnTunnelRepository tunnels,
      VpcRepository vpcs,
      SubnetRepository subnets,
      RouteTableRepository routeTables,
      RouteTableEntryRepository routeEntries,
      TenantNetworkPolicyRepository policies,
      DatacenterNetworkCapabilitiesRepository capabilities,
      GatewaysService gateways,
      EdgeReconcileTriggers triggers) {
    this.tunnels = tunnels;
    this.vpcs = vpcs;
    this.subnets = subnets;
    this.routeTables = routeTables;
    this.routeEntries = routeEntries;
    this.policies = policies;
    this.capabilities = capabilities;
    this.gateways = gateways;
    this.triggers = triggers;
  }

  /** What a request may set. Null means "not given". */
  public record Settings(
      String name,
      String peerAddress,
      String peerId,
      List<String> remoteCidrs,
      String preSharedKey) {

    /** Leaves the key out, so it cannot reach a log. */
    @Override
    public String toString() {
      return "Settings[name=" + name + ", peerAddress=" + peerAddress + "]";
    }
  }

  @Transactional(readOnly = true)
  public List<VpnTunnelEntity> list(UUID tenantId, UUID vpcId) {
    requireVpc(tenantId, vpcId);
    return tunnels.findByVpcId(vpcId);
  }

  @Transactional(readOnly = true)
  public VpnTunnelEntity get(UUID tenantId, UUID vpcId, UUID tunnelId) {
    requireVpc(tenantId, vpcId);
    return tunnels
        .findById(tunnelId)
        .filter(tunnel -> tunnel.getVpc().getId().equals(vpcId))
        .orElseThrow(() -> new EntityNotFoundException("VPN tunnel not found: " + tunnelId));
  }

  @Transactional
  public VpnTunnelEntity create(UUID tenantId, UUID vpcId, UUID floatingIpId, Settings settings) {
    VpcEntity vpc = requireVpc(tenantId, vpcId);
    if (vpc.getStatus() != VpcStatus.ACTIVE) {
      throw error(HttpStatus.CONFLICT, "VPC " + vpcId + " is being deleted");
    }
    if (!policies
        .findByTenantId(tenantId)
        .map(TenantNetworkPolicyEntity::isVpnAllowed)
        .orElse(false)) {
      throw error(HttpStatus.FORBIDDEN, "The network policy of this tenant does not allow VPN");
    }
    FloatingIpEntity floatingIp = gateways.getFloatingIp(tenantId, floatingIpId);
    UUID datacenterId = floatingIp.getDatacenter().getId();
    if (!capabilities
        .findByDatacenterId(datacenterId)
        .map(DatacenterNetworkCapabilitiesEntity::isVpnSupported)
        .orElse(false)) {
      throw invalid("Datacenter " + datacenterId + " does not support VPN");
    }
    if (subnets.findByVpcIdAndDatacenterId(vpcId, datacenterId).stream()
        .allMatch(subnet -> subnet.getStatus() == SubnetStatus.DELETING)) {
      throw invalid("The VPC has no subnet in the datacenter of the floating IP");
    }
    if (tunnels.existsByVpcId(vpcId)) {
      throw error(HttpStatus.CONFLICT, "VPC " + vpcId + " already has a VPN tunnel");
    }
    gateways.requireUnusedFloatingIp(tenantId, datacenterId, floatingIpId);

    VpnTunnelEntity tunnel = new VpnTunnelEntity();
    tunnel.setVpc(vpc);
    tunnel.setFloatingIp(floatingIp);
    tunnel.setName(requireName(settings.name()));
    tunnel.setPeerAddress(requirePeerAddress(settings.peerAddress(), floatingIp));
    tunnel.setPeerId(peerId(settings.peerId()));
    tunnel.setRemoteCidrs(requireRemoteCidrs(settings.remoteCidrs(), vpc));
    tunnel.setPreSharedKey(requireKey(settings.preSharedKey()));
    VpnTunnelEntity saved = tunnels.save(tunnel);
    triggers.afterChange(vpcId);
    return saved;
  }

  @Transactional
  public VpnTunnelEntity update(UUID tenantId, UUID vpcId, UUID tunnelId, Settings settings) {
    VpnTunnelEntity tunnel = get(tenantId, vpcId, tunnelId);
    boolean changed = false;
    if (settings.name() != null) {
      tunnel.setName(requireName(settings.name()));
    }
    if (settings.peerAddress() != null) {
      String address = requirePeerAddress(settings.peerAddress(), tunnel.getFloatingIp());
      changed |= !address.equals(tunnel.getPeerAddress());
      tunnel.setPeerAddress(address);
    }
    if (settings.peerId() != null) {
      String peerId = peerId(settings.peerId());
      changed |= !Objects.equals(peerId, tunnel.getPeerId());
      tunnel.setPeerId(peerId);
    }
    if (settings.remoteCidrs() != null) {
      List<String> remote = requireRemoteCidrs(settings.remoteCidrs(), tunnel.getVpc());
      changed |= !remote.equals(tunnel.getRemoteCidrs());
      tunnel.setRemoteCidrs(remote);
    }
    if (settings.preSharedKey() != null) {
      String key = requireKey(settings.preSharedKey());
      if (!key.equals(tunnel.getPreSharedKey())) {
        changed = true;
        tunnel.setPreSharedKey(key);
        tunnel.setPreSharedKeyVersion(tunnel.getPreSharedKeyVersion() + 1);
      }
    }
    if (changed) {
      tunnel.setStatus("PENDING");
      tunnel.setConnectionState("UNKNOWN");
    }
    VpnTunnelEntity saved = tunnels.save(tunnel);
    if (changed) {
      triggers.afterChange(vpcId);
    }
    return saved;
  }

  @Transactional
  public void delete(UUID tenantId, UUID vpcId, UUID tunnelId) {
    tunnels.delete(get(tenantId, vpcId, tunnelId));
    triggers.afterChange(vpcId);
  }

  private VpcEntity requireVpc(UUID tenantId, UUID vpcId) {
    return vpcs.findById(vpcId)
        .filter(vpc -> vpc.getTenant().getId().equals(tenantId))
        .orElseThrow(() -> new EntityNotFoundException("VPC not found: " + vpcId));
  }

  private static String requireName(String name) {
    if (name == null || name.isBlank() || name.length() > 255) {
      throw new IllegalArgumentException("name must have 1 to 255 characters");
    }
    return name;
  }

  private static String requirePeerAddress(String address, FloatingIpEntity local) {
    if (!Ipv4.isAddress(address)) {
      throw new IllegalArgumentException("peerAddress must be an IPv4 address");
    }
    if (Ipv4.contains("0.0.0.0/8", address)
        || Ipv4.contains("127.0.0.0/8", address)
        || Ipv4.contains("169.254.0.0/16", address)
        || Ipv4.contains("224.0.0.0/3", address)
        || address.equals(local.getIpAddress())) {
      throw invalid("peerAddress " + address + " cannot be the address of a remote gateway");
    }
    return Ipv4.toText(Ipv4.toLong(address));
  }

  private static String peerId(String peerId) {
    if (peerId == null || peerId.isBlank()) {
      return null;
    }
    if (!VpnPeerId.isValid(peerId)) {
      throw new IllegalArgumentException(
          "peerId must be an IPv4 address, a host name or an e-mail address");
    }
    return peerId;
  }

  private static String requireKey(String key) {
    if (key == null || !PRE_SHARED_KEY.matcher(key).matches()) {
      throw new IllegalArgumentException(
          "preSharedKey must have 20 to 128 printable ASCII characters without spaces");
    }
    return key;
  }

  private List<String> requireRemoteCidrs(List<String> cidrs, VpcEntity vpc) {
    if (cidrs == null || cidrs.isEmpty() || cidrs.size() > MAX_REMOTE_CIDRS) {
      throw new IllegalArgumentException(
          "remoteCidrs must have 1 to " + MAX_REMOTE_CIDRS + " networks");
    }
    for (int i = 0; i < cidrs.size(); i++) {
      String cidr = cidrs.get(i);
      if (!Ipv4.isCidr(cidr)) {
        throw new IllegalArgumentException("Not an IPv4 network: " + cidr);
      }
      if (!Ipv4.toText(Ipv4.network(cidr)).equals(cidr.substring(0, cidr.indexOf('/')))) {
        throw invalid("Remote network " + cidr + " does not start at its first address");
      }
      if (cidr.endsWith("/0")) {
        throw invalid("A tunnel cannot take all traffic of the VPC");
      }
      if (Ipv4.overlaps(cidr, vpc.getCidr())) {
        throw invalid("Remote network " + cidr + " overlaps the VPC network " + vpc.getCidr());
      }
      for (String other : cidrs.subList(0, i)) {
        if (Ipv4.overlaps(cidr, other)) {
          throw invalid("Remote networks " + other + " and " + cidr + " overlap");
        }
      }
    }
    for (RouteTableEntity table : routeTables.findByVpcId(vpc.getId())) {
      routeEntries.findByRouteTableId(table.getId()).stream()
          .filter(entry -> cidrs.contains(entry.getDestinationCidr()))
          .findFirst()
          .ifPresent(
              entry -> {
                throw error(
                    HttpStatus.CONFLICT,
                    "A route table already has a route to " + entry.getDestinationCidr());
              });
    }
    return cidrs.stream().sorted().toList();
  }

  private static ResponseStatusException invalid(String message) {
    return error(HttpStatus.UNPROCESSABLE_ENTITY, message);
  }

  private static ResponseStatusException error(HttpStatus status, String message) {
    return new ResponseStatusException(status, message);
  }
}
