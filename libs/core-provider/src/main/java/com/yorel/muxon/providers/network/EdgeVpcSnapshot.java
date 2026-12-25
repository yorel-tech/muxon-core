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
package com.yorel.muxon.providers.network;

import java.util.List;
import java.util.UUID;

/**
 * Consistent control-plane view of one VPC. The builder does not read the database; callers load
 * this snapshot inside one transaction.
 */
public record EdgeVpcSnapshot(
    UUID vpcId,
    UUID edgeNodeId,
    long generation,
    String advertisementMode,
    String upstreamNextHop,
    String upstreamOnLinkCidr,
    List<SubnetNic> subnets,
    List<RouteEntry> routes,
    List<NatGateway> natGateways,
    List<FloatingAssociation> floatingIps,
    List<AddressService> addressServices,
    List<EdgeDesiredState.EdgeLoadBalancer> loadBalancers,
    List<EdgeDesiredState.EdgeVpnTunnel> vpnTunnels) {

  public EdgeVpcSnapshot {
    subnets = subnets == null ? List.of() : List.copyOf(subnets);
    routes = routes == null ? List.of() : List.copyOf(routes);
    natGateways = natGateways == null ? List.of() : List.copyOf(natGateways);
    floatingIps = floatingIps == null ? List.of() : List.copyOf(floatingIps);
    addressServices = addressServices == null ? List.of() : List.copyOf(addressServices);
    loadBalancers = loadBalancers == null ? List.of() : List.copyOf(loadBalancers);
    vpnTunnels = vpnTunnels == null ? List.of() : List.copyOf(vpnTunnels);
  }

  /** Snapshot of a VPC without a VPN. */
  public EdgeVpcSnapshot(
      UUID vpcId,
      UUID edgeNodeId,
      long generation,
      String advertisementMode,
      String upstreamNextHop,
      List<SubnetNic> subnets,
      List<RouteEntry> routes,
      List<NatGateway> natGateways,
      List<FloatingAssociation> floatingIps,
      List<AddressService> addressServices,
      List<EdgeDesiredState.EdgeLoadBalancer> loadBalancers) {
    this(
        vpcId,
        edgeNodeId,
        generation,
        advertisementMode,
        upstreamNextHop,
        subnets,
        routes,
        natGateways,
        floatingIps,
        addressServices,
        loadBalancers,
        null);
  }

  /** A snapshot for an uplink whose own network is not known. */
  public EdgeVpcSnapshot(
      UUID vpcId,
      UUID edgeNodeId,
      long generation,
      String advertisementMode,
      String upstreamNextHop,
      List<SubnetNic> subnets,
      List<RouteEntry> routes,
      List<NatGateway> natGateways,
      List<FloatingAssociation> floatingIps,
      List<AddressService> addressServices,
      List<EdgeDesiredState.EdgeLoadBalancer> loadBalancers) {
    this(
        vpcId,
        edgeNodeId,
        generation,
        advertisementMode,
        upstreamNextHop,
        null,
        subnets,
        routes,
        natGateways,
        floatingIps,
        addressServices,
        loadBalancers);
  }

  public record SubnetNic(
      UUID subnetId, String cidr, String gatewayIp, String providerAttachment) {}

  public record RouteEntry(String destinationCidr, String targetType, String targetRef) {}

  public record NatGateway(
      UUID natGatewayId, UUID subnetId, String floatingIp, List<String> sourceCidrs) {
    public NatGateway {
      sourceCidrs = sourceCidrs == null ? List.of() : List.copyOf(sourceCidrs);
    }
  }

  public record FloatingAssociation(
      UUID floatingIpId, String publicIp, String privateIp, UUID vmId) {}

  /** Exactly one owner per subnet: EDGE_DHCP, PROXMOX_DHCP, EXTERNAL, or NONE. */
  public record AddressService(
      UUID subnetId,
      String owner,
      String cidr,
      String rangeStart,
      String rangeEnd,
      List<String> dnsServers) {
    public AddressService {
      dnsServers = dnsServers == null ? List.of() : List.copyOf(dnsServers);
    }
  }
}
