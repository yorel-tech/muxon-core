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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Complete desired edge state for one VPC generation.
 *
 * <p>The control plane sends the whole VPC picture (routes, gateways, floating IPs, DHCP, L4 load
 * balancers); the edge agent replaces the previous generation atomically. Repeated delivery of the
 * same generation is a no-op; older generations are rejected. Records are Jackson-serializable for
 * transport and round-trip tests.
 */
public record EdgeDesiredState(
    UUID vpcId,
    UUID edgeNodeId,
    long generation,
    String digest,
    List<EdgeSubnetAttachment> subnets,
    List<EdgeRoute> routes,
    List<EdgeFloatingIp> floatingIps,
    List<EdgeNatGateway> natGateways,
    List<EdgeDhcpSubnet> dhcpSubnets,
    List<EdgeLoadBalancer> loadBalancers,
    EdgeUplink uplink,
    List<EdgeVpnTunnel> vpnTunnels) {

  public EdgeDesiredState {
    subnets = subnets == null ? List.of() : List.copyOf(subnets);
    routes = routes == null ? List.of() : List.copyOf(routes);
    floatingIps = floatingIps == null ? List.of() : List.copyOf(floatingIps);
    natGateways = natGateways == null ? List.of() : List.copyOf(natGateways);
    dhcpSubnets = dhcpSubnets == null ? List.of() : List.copyOf(dhcpSubnets);
    loadBalancers = loadBalancers == null ? List.of() : List.copyOf(loadBalancers);
    vpnTunnels = vpnTunnels == null ? List.of() : List.copyOf(vpnTunnels);
  }

  /**
   * State without a VPN and without uplink settings: public addresses are on-link and there is no
   * next hop.
   */
  public EdgeDesiredState(
      UUID vpcId,
      UUID edgeNodeId,
      long generation,
      String digest,
      List<EdgeSubnetAttachment> subnets,
      List<EdgeRoute> routes,
      List<EdgeFloatingIp> floatingIps,
      List<EdgeNatGateway> natGateways,
      List<EdgeDhcpSubnet> dhcpSubnets,
      List<EdgeLoadBalancer> loadBalancers) {
    this(
        vpcId,
        edgeNodeId,
        generation,
        digest,
        subnets,
        routes,
        floatingIps,
        natGateways,
        dhcpSubnets,
        loadBalancers,
        null,
        null);
  }

  /**
   * How public addresses reach the edge. {@code ON_LINK} puts them on the uplink interface; {@code
   * STATIC_ROUTE} leaves them to the upstream router. {@code nextHop} is the upstream router.
   */
  public record EdgeUplink(String mode, String nextHop) {}

  /** The same state under another generation, with a fresh digest. */
  public EdgeDesiredState withGeneration(long next) {
    return new EdgeDesiredState(
            vpcId,
            edgeNodeId,
            next,
            null,
            subnets,
            routes,
            floatingIps,
            natGateways,
            dhcpSubnets,
            loadBalancers,
            uplink,
            vpnTunnels)
        .withDigest();
  }

  /**
   * Tenant segment attachment on the edge (interface + gateway address).
   *
   * <p>{@code providerAttachment} tells the agent which interface carries the segment: an interface
   * name, {@code mac=<address>} for a dedicated NIC, or {@code mac=<address>,vlan=<id>} for a VLAN
   * on a trunk NIC. Null means the interface already has its Muxon name.
   */
  public record EdgeSubnetAttachment(
      UUID subnetId, String cidr, String gatewayIp, String providerAttachment) {}

  /**
   * VPC route-table entry translation. Target types: LOCAL, INTERNET_GATEWAY, NAT_GATEWAY,
   * INSTANCE, and ON_LINK for the network of the uplink itself.
   */
  public record EdgeRoute(String destinationCidr, String targetType, String targetRef) {}

  /** Floating-IP DNAT/SNAT binding (public pool address to VM private address). */
  public record EdgeFloatingIp(UUID floatingIpId, String publicIp, String privateIp, UUID vmId) {}

  /** NAT gateway state for private-subnet egress. */
  public record EdgeNatGateway(
      UUID natGatewayId, UUID subnetId, String floatingIp, List<String> sourceCidrs) {
    public EdgeNatGateway {
      sourceCidrs = sourceCidrs == null ? List.of() : List.copyOf(sourceCidrs);
    }
  }

  /** DHCP service declaration for one subnet (edge-owned address services only). */
  public record EdgeDhcpSubnet(
      UUID subnetId, String cidr, String rangeStart, String rangeEnd, List<String> dnsServers) {
    public EdgeDhcpSubnet {
      dnsServers = dnsServers == null ? List.of() : List.copyOf(dnsServers);
    }
  }

  /** L4 (TCP/UDP) load balancer with listeners and weighted targets. */
  public record EdgeLoadBalancer(
      UUID loadBalancerId, String scheme, String frontendIp, List<EdgeListener> listeners) {
    public EdgeLoadBalancer {
      listeners = listeners == null ? List.of() : List.copyOf(listeners);
    }
  }

  public record EdgeListener(String protocol, int port, int targetPort, List<EdgeTarget> targets) {
    public EdgeListener {
      targets = targets == null ? List.of() : List.copyOf(targets);
    }
  }

  public record EdgeTarget(String ipAddress, int port, int weight) {}

  /**
   * Site-to-site IPsec tunnel between a public address of the VPC and a remote gateway.
   *
   * <p>{@code pskVersion} grows with every new pre-shared key. The digest contains the version and
   * not the key, because the digest is saved and a weak key could be guessed from it.
   */
  public record EdgeVpnTunnel(
      UUID tunnelId,
      String localIp,
      String peerIp,
      String peerId,
      List<String> localCidrs,
      List<String> remoteCidrs,
      int pskVersion,
      String psk) {
    public EdgeVpnTunnel {
      localCidrs = localCidrs == null ? List.of() : List.copyOf(localCidrs);
      remoteCidrs = remoteCidrs == null ? List.of() : List.copyOf(remoteCidrs);
    }

    /** Leaves the key out, so it cannot reach a log. */
    @Override
    public String toString() {
      return "EdgeVpnTunnel[" + digestText(this) + "]";
    }
  }

  /**
   * Compute the content digest for a state (generation excluded from the hash input is the caller's
   * choice; here generation is included so distinct generations never collide).
   */
  public static String computeDigest(EdgeDesiredState state) {
    try {
      StringBuilder canonical = new StringBuilder();
      canonical.append(state.vpcId).append('|').append(state.generation).append('|');
      appendSorted(
          canonical,
          state.subnets.stream()
              .map(s -> s.subnetId + "=" + s.cidr + "=" + s.gatewayIp + "=" + s.providerAttachment)
              .sorted()
              .toList());
      appendSorted(
          canonical,
          state.routes.stream()
              .map(r -> r.destinationCidr + "=" + r.targetType + "=" + r.targetRef)
              .sorted()
              .toList());
      appendSorted(
          canonical,
          state.floatingIps.stream()
              .map(f -> f.floatingIpId + "=" + f.publicIp + "=" + f.privateIp)
              .sorted()
              .toList());
      appendSorted(
          canonical,
          state.natGateways.stream()
              .map(
                  n ->
                      n.natGatewayId + "=" + n.floatingIp + "=" + String.join(",", n.sourceCidrs()))
              .sorted()
              .toList());
      appendSorted(
          canonical,
          state.dhcpSubnets.stream()
              .map(d -> d.subnetId + "=" + d.cidr + "=" + d.rangeStart + "=" + d.rangeEnd)
              .sorted()
              .toList());
      appendSorted(
          canonical,
          state.loadBalancers.stream().map(EdgeDesiredState::listenerDigest).sorted().toList());
      if (state.uplink != null) {
        canonical.append(state.uplink.mode).append('=').append(state.uplink.nextHop).append('|');
      }
      // Left out when empty, so an agent that does not know tunnels still accepts the digest.
      if (!state.vpnTunnels.isEmpty()) {
        appendSorted(
            canonical, state.vpnTunnels.stream().map(EdgeDesiredState::digestText).toList());
      }
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] hash = sha.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to compute edge desired-state digest", e);
    }
  }

  private static String digestText(EdgeVpnTunnel tunnel) {
    return String.join(
        "=",
        String.valueOf(tunnel.tunnelId),
        tunnel.localIp,
        tunnel.peerIp,
        tunnel.peerId,
        String.join(",", tunnel.localCidrs),
        String.join(",", tunnel.remoteCidrs),
        Integer.toString(tunnel.pskVersion));
  }

  private static String listenerDigest(EdgeLoadBalancer lb) {
    StringBuilder text = new StringBuilder();
    text.append(lb.loadBalancerId).append('=').append(lb.frontendIp).append('=');
    for (EdgeListener listener : lb.listeners) {
      text.append(listener.protocol)
          .append(':')
          .append(listener.port)
          .append(':')
          .append(listener.targetPort);
      for (EdgeTarget target : listener.targets) {
        text.append('@')
            .append(target.ipAddress)
            .append(':')
            .append(target.port)
            .append('w')
            .append(target.weight);
      }
      text.append(',');
    }
    return text.toString();
  }

  private static void appendSorted(StringBuilder sb, List<String> parts) {
    List<String> sorted = new ArrayList<>(parts);
    sorted.sort(Comparator.naturalOrder());
    for (String p : sorted) {
      sb.append(p).append(';');
    }
    sb.append('|');
  }

  /** Return a copy of this state with the digest field populated from content. */
  public EdgeDesiredState withDigest() {
    return new EdgeDesiredState(
        vpcId,
        edgeNodeId,
        generation,
        computeDigest(this),
        subnets,
        routes,
        floatingIps,
        natGateways,
        dhcpSubnets,
        loadBalancers,
        uplink,
        vpnTunnels);
  }
}
