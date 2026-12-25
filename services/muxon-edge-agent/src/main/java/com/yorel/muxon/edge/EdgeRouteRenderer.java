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

import com.yorel.muxon.edge.DataplaneRenderer.DataplaneCommand;
import com.yorel.muxon.edge.DataplaneRenderer.OnFailure;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeFloatingIp;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeNatGateway;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeRoute;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import com.yorel.muxon.providers.network.Ipv4;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Policy routes and public-uplink addresses for one VPC generation. */
public final class EdgeRouteRenderer {

  public static final String PUBLIC_IFACE = "muxonpub";

  private EdgeRouteRenderer() {}

  public static List<DataplaneCommand> render(EdgeDesiredState state, int table) {
    List<DataplaneCommand> commands = new ArrayList<>();
    if (state == null) {
      return commands;
    }
    for (EdgeRoute route : state.routes()) {
      commands.addAll(route(state, route, table));
    }
    for (String address : publicAddresses(state)) {
      commands.add(address(address));
    }
    return List.copyOf(commands);
  }

  /**
   * Addresses the edge answers for on the uplink. When the upstream router owns the public
   * addresses, only the VPN addresses are left, because the edge itself is the end of a tunnel.
   */
  static Set<String> publicAddresses(EdgeDesiredState state) {
    Set<String> addresses = new TreeSet<>();
    if (state.uplink() != null && "STATIC_ROUTE".equals(state.uplink().mode())) {
      VpnRenderer.tunnels(state).forEach(tunnel -> addresses.add(tunnel.localIp()));
      return addresses;
    }
    return ownedAddresses(state);
  }

  /** Every public address this VPC uses, on-link or routed. */
  static Set<String> ownedAddresses(EdgeDesiredState state) {
    Set<String> addresses = new TreeSet<>();
    for (EdgeFloatingIp floating : state.floatingIps()) {
      addresses.add(floating.publicIp());
    }
    for (EdgeNatGateway nat : state.natGateways()) {
      if (nat.floatingIp() != null) {
        addresses.add(nat.floatingIp());
      }
    }
    for (EdgeLoadBalancer lb : state.loadBalancers()) {
      if (lb.frontendIp() != null) {
        addresses.add(lb.frontendIp());
      }
    }
    VpnRenderer.tunnels(state).forEach(tunnel -> addresses.add(tunnel.localIp()));
    return addresses;
  }

  private static DataplaneCommand address(String ip) {
    return command(OnFailure.REQUIRE, "ip", "addr", "replace", ip + "/32", "dev", PUBLIC_IFACE);
  }

  private static List<DataplaneCommand> route(EdgeDesiredState state, EdgeRoute route, int table) {
    String type = route.targetType();
    String tableId = Integer.toString(table);
    return switch (type) {
      case "LOCAL" ->
          List.of(
              replace(
                  route.destinationCidr(),
                  List.of("dev", deviceForSubnet(state, route.targetRef())),
                  tableId));
      case "ON_LINK" ->
          List.of(
              replace(
                  route.destinationCidr(), List.of("dev", PUBLIC_IFACE, "scope", "link"), tableId));
      case "INTERNET_GATEWAY", "NAT_GATEWAY" -> List.of(uplink(state, route, tableId));
      case "INSTANCE" ->
          List.of(
              replace(
                  route.destinationCidr(),
                  List.of(
                      "via", route.targetRef(), "dev", deviceForAddress(state, route.targetRef())),
                  tableId));
      case "VPC_PEERING" ->
          throw new EdgeAgentException(
              EdgeAgentException.Reason.INVALID, "VPC_PEERING is not supported in OSS");
      default ->
          throw new EdgeAgentException(
              EdgeAgentException.Reason.INVALID, "unsupported route target " + type);
    };
  }

  private static DataplaneCommand uplink(EdgeDesiredState state, EdgeRoute route, String tableId) {
    String hop = nextHop(state, route);
    if (hop == null) {
      return replace(route.destinationCidr(), List.of("dev", PUBLIC_IFACE), tableId);
    }
    return replace(
        route.destinationCidr(), List.of("via", hop, "dev", PUBLIC_IFACE, "onlink"), tableId);
  }

  private static String nextHop(EdgeDesiredState state, EdgeRoute route) {
    if (state.uplink() != null && state.uplink().nextHop() != null) {
      return state.uplink().nextHop();
    }
    if ("NAT_GATEWAY".equals(route.targetType())) {
      return null;
    }
    String ref = route.targetRef() == null ? "" : route.targetRef();
    if ("ON_LINK".equals(ref)) {
      return null;
    }
    if (ref.startsWith("STATIC_ROUTE:") || ref.startsWith("ON_LINK:")) {
      return ref.substring(ref.indexOf(':') + 1);
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.INVALID, "advertisement mode must be ON_LINK or STATIC_ROUTE");
  }

  private static String deviceForSubnet(EdgeDesiredState state, String subnetId) {
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      if (subnet.subnetId() != null && subnet.subnetId().toString().equals(subnetId)) {
        return NftablesRenderer.deviceName(subnet);
      }
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.INVALID, "LOCAL route has no subnet interface");
  }

  private static String deviceForAddress(EdgeDesiredState state, String address) {
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      if (Ipv4.contains(subnet.cidr(), address)) {
        return NftablesRenderer.deviceName(subnet);
      }
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.INVALID, "INSTANCE next hop is outside every subnet");
  }

  private static DataplaneCommand replace(String cidr, List<String> via, String tableId) {
    List<String> argv = new ArrayList<>();
    argv.add("ip");
    argv.add("route");
    argv.add("replace");
    argv.add(cidr);
    argv.addAll(via);
    argv.add("table");
    argv.add(tableId);
    return command(OnFailure.REQUIRE, argv.toArray(String[]::new));
  }

  private static DataplaneCommand command(OnFailure onFailure, String... argv) {
    return new DataplaneCommand(List.of(argv), onFailure);
  }
}
