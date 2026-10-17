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

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeDhcpSubnet;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeFloatingIp;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeNatGateway;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** NAT, floating-IP, and anti-spoof rules inside {@code table inet muxon}. */
final class NorthSouthNft {

  private NorthSouthNft() {}

  static void forwardGuards(StringBuilder script, List<EdgeDesiredState> states) {
    if (states == null) {
      return;
    }
    for (EdgeDesiredState state : states) {
      for (EdgeSubnetAttachment subnet : state.subnets()) {
        String iface = NftablesRenderer.deviceName(subnet);
        script
            .append("add rule inet muxon forward iifname \"")
            .append(iface)
            .append("\" ip saddr != ")
            .append(subnet.cidr())
            .append(" drop\n");
      }
      for (EdgeFloatingIp floating : state.floatingIps()) {
        script
            .append("add rule inet muxon forward iifname \"")
            .append(EdgeRouteRenderer.PUBLIC_IFACE)
            .append("\" ip daddr ")
            .append(floating.privateIp())
            .append(" accept\n");
      }
    }
  }

  static void nat(StringBuilder script, List<EdgeDesiredState> states) {
    script.append("destroy chain inet muxon prerouting\n");
    script.append(
        "add chain inet muxon prerouting { type nat hook prerouting priority 0; policy accept; }\n");
    script.append("flush chain inet muxon prerouting\n");
    script.append("destroy chain inet muxon postrouting\n");
    script.append(
        "add chain inet muxon postrouting "
            + "{ type nat hook postrouting priority 100; policy accept; }\n");
    script.append("flush chain inet muxon postrouting\n");
    if (states == null) {
      return;
    }
    for (EdgeDesiredState state : states) {
      for (EdgeFloatingIp floating : state.floatingIps()) {
        script
            .append("add rule inet muxon prerouting iifname \"")
            .append(EdgeRouteRenderer.PUBLIC_IFACE)
            .append("\" ip daddr ")
            .append(floating.publicIp())
            .append(" counter dnat to ")
            .append(floating.privateIp())
            .append('\n');
        script
            .append("add rule inet muxon postrouting oifname \"")
            .append(EdgeRouteRenderer.PUBLIC_IFACE)
            .append("\" ip saddr ")
            .append(floating.privateIp())
            .append(" counter snat to ")
            .append(floating.publicIp())
            .append('\n');
      }
      for (EdgeNatGateway nat : state.natGateways()) {
        List<String> sources =
            nat.sourceCidrs().isEmpty() ? subnetCidrs(state, nat) : nat.sourceCidrs();
        for (String source : sources) {
          script
              .append("add rule inet muxon postrouting oifname \"")
              .append(EdgeRouteRenderer.PUBLIC_IFACE)
              .append("\" ip saddr ")
              .append(source)
              .append(" counter snat to ")
              .append(nat.floatingIp())
              .append('\n');
        }
      }
    }
  }

  private static List<String> subnetCidrs(EdgeDesiredState state, EdgeNatGateway nat) {
    List<String> cidrs = new ArrayList<>();
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      if (nat.subnetId() == null || nat.subnetId().equals(subnet.subnetId())) {
        cidrs.add(subnet.cidr());
      }
    }
    return cidrs;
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
