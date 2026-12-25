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
package com.yorel.muxon.edge;

import static com.yorel.muxon.edge.NftablesRenderer.rule;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeDhcpSubnet;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeFloatingIp;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeNatGateway;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** NAT, floating-IP, load-balancer, and anti-spoof rules inside {@code table inet muxon}. */
final class NorthSouthNft {

  private NorthSouthNft() {}

  static void render(StringBuilder script, EdgeDesiredState state, int mark) {
    String uplink = "\"" + EdgeRouteRenderer.PUBLIC_IFACE + "\"";
    String vrf = "\"" + EdgeNames.vrf(state.vpcId()) + "\"";
    List<String> devices = new ArrayList<>();
    for (EdgeVpnTunnel tunnel : VpnRenderer.tunnels(state)) {
      vpn(script, state, tunnel, mark);
    }
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      String device = "\"" + NftablesRenderer.deviceName(subnet) + "\"";
      devices.add(device);
      rule(script, "zones", "iifname " + device + " ct original zone set " + mark);
      rule(
          script,
          "classify",
          "iifname "
              + device
              + " ip saddr != "
              + subnet.cidr()
              + " ip saddr != 0.0.0.0 counter drop");
      rule(script, "classify", "iifname " + device + " ct mark set " + mark);
    }
    for (EdgeVpnTunnel tunnel : VpnRenderer.tunnels(state)) {
      devices.add("\"" + VpnRenderer.name(tunnel.tunnelId()) + "\"");
    }
    String own = set(devices);

    // Tenants may ping their gateway and use its DHCP port. Nothing else on the edge is theirs.
    String tenant = "iifname " + set(concat(devices, vrf));
    rule(script, "input", tenant + " ct state established,related accept");
    rule(script, "input", tenant + " ip protocol icmp accept");
    rule(script, "input", tenant + " udp dport 67 accept");
    rule(script, "input", tenant + " drop");
    for (EdgeVpnTunnel tunnel : VpnRenderer.tunnels(state)) {
      String peer =
          "iifname "
              + uplink
              + " ip saddr "
              + tunnel.peerIp()
              + " ip daddr "
              + tunnel.localIp()
              + " ";
      rule(script, "input", peer + "ip protocol esp accept");
      rule(script, "input", peer + "udp dport { 500, 4500 } accept");
    }
    Set<String> publicAddresses = EdgeRouteRenderer.ownedAddresses(state);
    if (!publicAddresses.isEmpty()) {
      rule(
          script,
          "input",
          "iifname " + uplink + " ip daddr " + set(publicAddresses) + " ip protocol != icmp drop");
    }

    rule(script, "forward", "oifname " + own + " ct mark != " + mark + " drop");
    rule(
        script,
        "forward",
        "iifname " + uplink + " oifname " + own + " ct mark " + mark + " ct status dnat accept");

    Set<String> egress = new TreeSet<>();
    for (EdgeFloatingIp floating : state.floatingIps()) {
      inbound(script, uplink, floating.publicIp(), mark);
      rule(
          script,
          "prerouting",
          "iifname "
              + uplink
              + " ip daddr "
              + floating.publicIp()
              + " counter dnat ip to "
              + floating.privateIp());
      snat(script, uplink, mark, floating.privateIp(), floating.publicIp());
      egress.add(floating.privateIp());
    }
    for (EdgeNatGateway nat : state.natGateways()) {
      for (String source : nat.sourceCidrs()) {
        snat(script, uplink, mark, source, nat.floatingIp());
        egress.add(source);
      }
    }
    for (String source : egress) {
      rule(
          script,
          "forward",
          "oifname " + uplink + " ct mark " + mark + " ip saddr " + source + " accept");
    }
    for (EdgeLoadBalancer lb : state.loadBalancers()) {
      inbound(script, uplink, lb.frontendIp(), mark);
      for (EdgeListener listener : lb.listeners()) {
        balance(script, uplink, lb.frontendIp(), listener);
      }
    }
  }

  /**
   * Traffic of a tunnel stays in the conntrack zone of the VPC in both directions. A packet keeps
   * the first zone it gets, so these rules must come before the general rule of the subnet.
   */
  private static void vpn(
      StringBuilder script, EdgeDesiredState state, EdgeVpnTunnel tunnel, int mark) {
    String device = "\"" + VpnRenderer.name(tunnel.tunnelId()) + "\"";
    String remote = set(tunnel.remoteCidrs());
    rule(script, "zones", "iifname " + device + " ct zone set " + mark);
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      rule(
          script,
          "zones",
          "iifname \""
              + NftablesRenderer.deviceName(subnet)
              + "\" ip daddr "
              + remote
              + " ct zone set "
              + mark);
    }
    rule(script, "classify", "iifname " + device + " ct mark set " + mark);
    // IPsec makes packets longer, and many networks drop the messages that would tell the sender.
    String clamp = " tcp flags syn tcp option maxseg size set " + VpnRenderer.MSS;
    rule(script, "mss", "oifname " + device + clamp);
    rule(script, "mss", "ct mark " + mark + " ip saddr " + remote + clamp);
  }

  /** Marks new connections to a public address so they are routed inside this VPC. */
  private static void inbound(StringBuilder script, String uplink, String address, int mark) {
    rule(
        script,
        "classify",
        "iifname " + uplink + " ip daddr " + address + " ct state new ct mark set " + mark);
  }

  private static void snat(
      StringBuilder script, String uplink, int mark, String source, String address) {
    rule(
        script,
        "postrouting",
        "oifname "
            + uplink
            + " ct mark "
            + mark
            + " ip saddr "
            + source
            + " counter snat ip to "
            + address);
  }

  /** Weighted random choice per connection. A target with weight zero gets no new connections. */
  private static void balance(
      StringBuilder script, String uplink, String frontend, EdgeListener listener) {
    String protocol = protocol(listener.protocol());
    List<String> targets = new ArrayList<>();
    int total = 0;
    for (EdgeTarget target : listener.targets()) {
      if (target.weight() <= 0) {
        continue;
      }
      int port = target.port() > 0 ? target.port() : listener.targetPort();
      int last = total + target.weight() - 1;
      String slot = target.weight() == 1 ? Integer.toString(total) : total + "-" + last;
      targets.add(slot + " : " + target.ipAddress() + " . " + port);
      total += target.weight();
    }
    if (targets.isEmpty()) {
      return;
    }
    rule(
        script,
        "prerouting",
        "iifname "
            + uplink
            + " ip daddr "
            + frontend
            + " "
            + protocol
            + " dport "
            + listener.port()
            + " counter dnat ip to numgen random mod "
            + total
            + " map "
            + set(targets));
  }

  private static String protocol(String protocol) {
    String value = protocol == null ? "" : protocol.toLowerCase(Locale.ROOT);
    if (!"tcp".equals(value) && !"udp".equals(value)) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID,
          "OSS load balancers support TCP and UDP, not " + protocol);
    }
    return value;
  }

  private static String set(Collection<String> members) {
    return "{ " + String.join(", ", members) + " }";
  }

  private static List<String> concat(List<String> first, String last) {
    List<String> all = new ArrayList<>(first);
    all.add(last);
    return all;
  }

  static String dhcpConfig(EdgeDesiredState state) {
    StringBuilder config = new StringBuilder();
    for (EdgeDhcpSubnet dhcp : state.dhcpSubnets()) {
      String iface = iface(state, dhcp.subnetId());
      config.append("interface=").append(iface).append('\n');
      config
          .append("dhcp-range=")
          .append(dhcp.rangeStart())
          .append(',')
          .append(dhcp.rangeEnd())
          .append(",12h\n");
    }
    return config.toString();
  }

  private static String iface(EdgeDesiredState state, UUID subnetId) {
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      if (subnet.subnetId().equals(subnetId)) {
        return NftablesRenderer.deviceName(subnet);
      }
    }
    return EdgeNames.iface(subnetId);
  }
}
