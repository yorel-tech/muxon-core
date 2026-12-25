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

import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeDhcpSubnet;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeFloatingIp;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeNatGateway;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeRoute;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeUplink;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.AddressService;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.FloatingAssociation;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.NatGateway;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.SubnetNic;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Translates one VPC snapshot into a byte-stable desired-state document. */
public final class EdgeDesiredStateBuilder {

  public static final Set<String> ADDRESS_OWNERS =
      Set.of("EDGE_DHCP", "PROXMOX_DHCP", "EXTERNAL", "NONE");

  private EdgeDesiredStateBuilder() {}

  public static EdgeDesiredState build(EdgeVpcSnapshot snapshot) {
    if (snapshot == null || snapshot.vpcId() == null || snapshot.edgeNodeId() == null) {
      throw new IllegalArgumentException("vpcId and edgeNodeId are required");
    }
    String mode = requireAdvertisement(snapshot);
    List<EdgeSubnetAttachment> subnets = new ArrayList<>();
    for (SubnetNic subnet : snapshot.subnets()) {
      subnets.add(
          new EdgeSubnetAttachment(
              subnet.subnetId(), subnet.cidr(), subnet.gatewayIp(), subnet.providerAttachment()));
    }
    subnets.sort(Comparator.comparing(EdgeSubnetAttachment::subnetId));
    List<EdgeRoute> routes = new ArrayList<>();
    for (EdgeSubnetAttachment subnet : subnets) {
      routes.add(new EdgeRoute(subnet.cidr(), "LOCAL", subnet.subnetId().toString()));
    }
    for (RouteEntry route : snapshot.routes()) {
      routes.add(translate(route, mode, snapshot.upstreamNextHop()));
    }
    EdgeRoute onLink = onLinkRoute(snapshot, mode, routes);
    if (onLink != null) {
      routes.add(onLink);
    }
    routes.sort(
        Comparator.comparing(
            route -> route.destinationCidr() + route.targetType() + route.targetRef()));
    List<EdgeNatGateway> nats = new ArrayList<>();
    for (NatGateway nat : snapshot.natGateways()) {
      List<String> sources = new ArrayList<>(nat.sourceCidrs());
      sources.sort(Comparator.naturalOrder());
      nats.add(new EdgeNatGateway(nat.natGatewayId(), nat.subnetId(), nat.floatingIp(), sources));
    }
    nats.sort(Comparator.comparing(EdgeNatGateway::natGatewayId));
    List<EdgeFloatingIp> floats = new ArrayList<>();
    for (FloatingAssociation floating : snapshot.floatingIps()) {
      floats.add(
          new EdgeFloatingIp(
              floating.floatingIpId(), floating.publicIp(), floating.privateIp(), floating.vmId()));
    }
    floats.sort(Comparator.comparing(EdgeFloatingIp::floatingIpId));
    List<EdgeDhcpSubnet> dhcp = dhcp(snapshot.addressServices());
    List<EdgeDesiredState.EdgeLoadBalancer> loadBalancers = normalize(snapshot.loadBalancers());
    return new EdgeDesiredState(
            snapshot.vpcId(),
            snapshot.edgeNodeId(),
            Math.max(1, snapshot.generation()),
            null,
            subnets,
            routes,
            floats,
            nats,
            dhcp,
            loadBalancers,
            new EdgeUplink(mode, blankToNull(snapshot.upstreamNextHop())),
            tunnels(snapshot.vpnTunnels()))
        .withDigest();
  }

  /**
   * Keeps the active generation when the content digest matches. A changed snapshot advances the
   * generation by one.
   */
  public static EdgeDesiredState coalesce(EdgeDesiredState built, EdgeDesiredState active) {
    if (built == null) {
      throw new IllegalArgumentException("desired state is required");
    }
    if (active != null && contentDigest(built).equals(contentDigest(active))) {
      return active;
    }
    long generation = active == null ? built.generation() : active.generation() + 1;
    return built.withGeneration(generation);
  }

  public static String contentDigest(EdgeDesiredState state) {
    EdgeDesiredState normalized =
        new EdgeDesiredState(
            state.vpcId(),
            state.edgeNodeId(),
            0,
            null,
            state.subnets(),
            state.routes(),
            state.floatingIps(),
            state.natGateways(),
            state.dhcpSubnets(),
            state.loadBalancers(),
            state.uplink(),
            state.vpnTunnels());
    return EdgeDesiredState.computeDigest(normalized);
  }

  private static EdgeRoute translate(RouteEntry route, String mode, String upstream) {
    String type = route.targetType() == null ? "" : route.targetType();
    return switch (type) {
      case "LOCAL" -> new EdgeRoute(route.destinationCidr(), "LOCAL", route.targetRef());
      case "INTERNET_GATEWAY" ->
          new EdgeRoute(route.destinationCidr(), "INTERNET_GATEWAY", uplinkRef(mode, upstream));
      case "NAT_GATEWAY" ->
          new EdgeRoute(route.destinationCidr(), "NAT_GATEWAY", route.targetRef());
      case "INSTANCE" -> {
        if (route.targetRef() == null || route.targetRef().isBlank()) {
          throw new IllegalArgumentException("INSTANCE route requires a private address");
        }
        yield new EdgeRoute(route.destinationCidr(), "INSTANCE", route.targetRef());
      }
      case "VPC_PEERING" ->
          throw new IllegalArgumentException("VPC_PEERING is not supported in OSS");
      default -> throw new IllegalArgumentException("unsupported route target " + type);
    };
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  static String uplinkRef(String mode, String upstream) {
    if ("ON_LINK".equals(mode)) {
      return upstream == null || upstream.isBlank() ? "ON_LINK" : "ON_LINK:" + upstream;
    }
    if ("STATIC_ROUTE".equals(mode)) {
      if (upstream == null || upstream.isBlank()) {
        throw new IllegalArgumentException("STATIC_ROUTE requires an upstream next hop");
      }
      return "STATIC_ROUTE:" + upstream;
    }
    throw new IllegalArgumentException("advertisement mode must be ON_LINK or STATIC_ROUTE");
  }

  /**
   * The network of the uplink itself. Without this route, answers to machines on that network go to
   * the upstream router, which drops them because it did not see the request. Routes, subnets and
   * remote VPN networks of the VPC win over it.
   */
  private static EdgeRoute onLinkRoute(
      EdgeVpcSnapshot snapshot, String mode, List<EdgeRoute> routes) {
    String cidr = blankToNull(snapshot.upstreamOnLinkCidr());
    if (cidr == null || !"ON_LINK".equals(mode)) {
      return null;
    }
    String network =
        Ipv4.toText(Ipv4.network(cidr)) + cidr.substring(cidr.indexOf('/')); // without host bits
    boolean usesUplink =
        routes.stream()
            .map(EdgeRoute::targetType)
            .anyMatch(type -> "INTERNET_GATEWAY".equals(type) || "NAT_GATEWAY".equals(type));
    boolean taken =
        routes.stream().anyMatch(route -> network.equals(route.destinationCidr()))
            || snapshot.subnets().stream().anyMatch(subnet -> Ipv4.overlaps(network, subnet.cidr()))
            || snapshot.vpnTunnels().stream()
                .flatMap(tunnel -> tunnel.remoteCidrs().stream())
                .anyMatch(remote -> Ipv4.overlaps(network, remote));
    return usesUplink && !taken ? new EdgeRoute(network, "ON_LINK", "") : null;
  }

  private static String requireAdvertisement(EdgeVpcSnapshot snapshot) {
    String mode = snapshot.advertisementMode() == null ? "ON_LINK" : snapshot.advertisementMode();
    if (!"ON_LINK".equals(mode) && !"STATIC_ROUTE".equals(mode)) {
      throw new IllegalArgumentException("advertisement mode must be ON_LINK or STATIC_ROUTE");
    }
    if ("STATIC_ROUTE".equals(mode)
        && (snapshot.upstreamNextHop() == null || snapshot.upstreamNextHop().isBlank())) {
      throw new IllegalArgumentException("STATIC_ROUTE requires an upstream next hop");
    }
    return mode;
  }

  private static List<EdgeLoadBalancer> normalize(List<EdgeLoadBalancer> loadBalancers) {
    List<EdgeLoadBalancer> normalized = new ArrayList<>();
    for (EdgeLoadBalancer lb : loadBalancers) {
      List<EdgeListener> listeners = new ArrayList<>();
      for (EdgeListener listener : lb.listeners()) {
        List<EdgeTarget> targets = new ArrayList<>(listener.targets());
        targets.sort(
            Comparator.comparing(
                target -> String.valueOf(target.ipAddress()) + ":" + target.port()));
        listeners.add(
            new EdgeListener(listener.protocol(), listener.port(), listener.targetPort(), targets));
      }
      listeners.sort(Comparator.comparing(listener -> listener.protocol() + ":" + listener.port()));
      normalized.add(
          new EdgeLoadBalancer(lb.loadBalancerId(), lb.scheme(), lb.frontendIp(), listeners));
    }
    normalized.sort(Comparator.comparing(EdgeLoadBalancer::loadBalancerId));
    return List.copyOf(normalized);
  }

  private static List<EdgeVpnTunnel> tunnels(List<EdgeVpnTunnel> tunnels) {
    return tunnels.stream()
        .map(
            tunnel ->
                new EdgeVpnTunnel(
                    tunnel.tunnelId(),
                    tunnel.localIp(),
                    tunnel.peerIp(),
                    tunnel.peerId(),
                    tunnel.localCidrs().stream().sorted().toList(),
                    tunnel.remoteCidrs().stream().sorted().toList(),
                    tunnel.pskVersion(),
                    tunnel.psk()))
        .sorted(Comparator.comparing(EdgeVpnTunnel::tunnelId))
        .toList();
  }

  private static List<EdgeDhcpSubnet> dhcp(List<AddressService> services) {
    List<EdgeDhcpSubnet> dhcp = new ArrayList<>();
    Map<UUID, String> owners = new LinkedHashMap<>();
    for (AddressService service : services) {
      if (service.owner() == null || !ADDRESS_OWNERS.contains(service.owner())) {
        throw new IllegalArgumentException("address service owner is not recognized");
      }
      String previous = owners.put(service.subnetId(), service.owner());
      if (previous != null) {
        throw new IllegalArgumentException(
            "subnet " + service.subnetId() + " has more than one address-service owner");
      }
      if (!"EDGE_DHCP".equals(service.owner())) {
        continue;
      }
      dhcp.add(
          new EdgeDhcpSubnet(
              service.subnetId(),
              service.cidr(),
              service.rangeStart(),
              service.rangeEnd(),
              service.dnsServers()));
    }
    dhcp.sort(Comparator.comparing(EdgeDhcpSubnet::subnetId));
    return List.copyOf(dhcp);
  }
}
