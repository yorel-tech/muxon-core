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
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeNatGateway;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeRoute;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.ArrayList;
import java.util.List;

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
    for (EdgeFloatingIp floating : state.floatingIps()) {
      if (onLink(state)) {
        commands.add(address(floating.publicIp()));
      }
    }
    for (EdgeNatGateway nat : state.natGateways()) {
      if (onLink(state) && nat.floatingIp() != null) {
        commands.add(address(nat.floatingIp()));
      }
    }
    return List.copyOf(commands);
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
      case "INTERNET_GATEWAY" -> List.of(uplink(route, tableId));
      case "NAT_GATEWAY" ->
          List.of(replace(route.destinationCidr(), List.of("dev", PUBLIC_IFACE), tableId));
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

  private static DataplaneCommand uplink(EdgeRoute route, String tableId) {
    String ref = route.targetRef() == null ? "" : route.targetRef();
    if ("ON_LINK".equals(ref)) {
      return replace(route.destinationCidr(), List.of("dev", PUBLIC_IFACE), tableId);
    }
    if (ref.startsWith("STATIC_ROUTE:")) {
      String hop = ref.substring("STATIC_ROUTE:".length());
      return replace(route.destinationCidr(), List.of("via", hop, "dev", PUBLIC_IFACE), tableId);
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.INVALID, "advertisement mode must be ON_LINK or STATIC_ROUTE");
  }

  private static boolean onLink(EdgeDesiredState state) {
    for (EdgeRoute route : state.routes()) {
      if ("INTERNET_GATEWAY".equals(route.targetType()) && "ON_LINK".equals(route.targetRef())) {
        return true;
      }
    }
    return false;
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
      if (contains(subnet.cidr(), address)) {
        return NftablesRenderer.deviceName(subnet);
      }
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.INVALID, "INSTANCE next hop is outside every subnet");
  }

  static boolean contains(String cidr, String address) {
    if (cidr == null || address == null || !cidr.contains("/")) {
      return false;
    }
    String[] parts = cidr.split("/");
    int prefix = Integer.parseInt(parts[1]);
    long network = ipv4(parts[0]);
    long host = ipv4(address);
    if (prefix == 0) {
      return true;
    }
    long mask = prefix == 32 ? 0xFFFFFFFFL : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    return (network & mask) == (host & mask);
  }

  private static long ipv4(String address) {
    String[] octets = address.split("\\.");
    if (octets.length != 4) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "invalid IPv4 " + address);
    }
    long value = 0;
    for (String octet : octets) {
      int piece = Integer.parseInt(octet);
      value = (value << 8) | piece;
    }
    return value;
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
