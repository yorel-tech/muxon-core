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
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Per-VPC VRF, connected routes, and policy rules.
 *
 * <p>Each VPC owns one routing table and one VRF. Overlapping tenant CIDRs stay isolated because a
 * packet is forwarded only inside the VRF selected by its ingress interface. Commands never flush
 * the main table or any other VRF.
 */
public final class DataplaneRenderer {

  public enum OnFailure {
    REQUIRE,
    IGNORE_EXISTS,
    IGNORE_MISSING
  }

  public record DataplaneCommand(List<String> argv, OnFailure onFailure) {}

  /** Recommended by the kernel VRF documentation; any real route wins over it. */
  private static final String UNREACHABLE_METRIC = "4278198272";

  private static final String MARK_RULE_PREF = "900";

  private DataplaneRenderer() {}

  public static List<DataplaneCommand> render(EdgeDesiredState state) {
    if (state == null || state.vpcId() == null) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "vpcId is required");
    }
    return render(state, EdgeNames.tableId(state.vpcId()));
  }

  /** {@code table} is the routing table, conntrack zone, and packet mark owned by this VPC. */
  public static List<DataplaneCommand> render(EdgeDesiredState state, int table) {
    if (state.subnets().isEmpty()) {
      return List.of();
    }
    String vrf = EdgeNames.vrf(state.vpcId());
    String tableId = Integer.toString(table);
    List<DataplaneCommand> commands = new ArrayList<>();
    commands.add(
        cmd(OnFailure.IGNORE_EXISTS, "ip", "link", "add", vrf, "type", "vrf", "table", tableId));
    commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", vrf, "up"));
    // Without this a tenant packet that matches no VPC route would use the management routes.
    commands.add(
        cmd(
            OnFailure.REQUIRE,
            "ip",
            "route",
            "replace",
            "unreachable",
            "default",
            "metric",
            UNREACHABLE_METRIC,
            "table",
            tableId));
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      String dev = NftablesRenderer.deviceName(subnet);
      String address = subnet.gatewayIp() + "/" + prefix(subnet.cidr());
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", dev, "master", vrf));
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", dev, "up"));
      commands.add(cmd(OnFailure.REQUIRE, "ip", "addr", "replace", address, "dev", dev));
      commands.add(
          cmd(
              OnFailure.REQUIRE,
              "ip",
              "route",
              "replace",
              subnet.cidr(),
              "dev",
              dev,
              "table",
              tableId));
      commands.add(sysctl(dev, "forwarding"));
    }
    commands.add(sysctl(vrf, "forwarding"));
    if (needsPublicUplink(state)) {
      // The uplink is shared by every VPC, so it stays outside the VRFs. Return traffic finds its
      // VPC through the packet mark that nftables restores from the connection.
      String pub = EdgeRouteRenderer.PUBLIC_IFACE;
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", pub, "up"));
      commands.add(sysctl(pub, "forwarding"));
      commands.add(sysctl(pub, "src_valid_mark"));
      // By default Linux answers ARP for an address on any card. With the management card on the
      // same network, traffic for a public address could arrive there and miss the uplink rules.
      // The kernel uses the higher of the "all" and the card's value, so this covers every card.
      commands.add(sysctl("all", "arp_ignore", 1));
      commands.add(sysctl("all", "arp_announce", 2));
      commands.add(
          cmd(
              OnFailure.IGNORE_EXISTS,
              "ip",
              "rule",
              "add",
              "pref",
              MARK_RULE_PREF,
              "fwmark",
              tableId,
              "lookup",
              tableId));
    }
    commands.addAll(EdgeRouteRenderer.render(state, table));
    commands.addAll(VpnRenderer.render(state, table));
    return List.copyOf(commands);
  }

  /** Removes what the previous generation installed and the next one no longer has. */
  public static List<DataplaneCommand> cleanup(
      EdgeDesiredState previous, EdgeDesiredState next, int table) {
    if (previous == null) {
      return List.of();
    }
    String tableId = Integer.toString(table);
    List<DataplaneCommand> commands = new ArrayList<>();
    for (EdgeDesiredState.EdgeRoute route : previous.routes()) {
      boolean kept =
          next.routes().stream().anyMatch(r -> r.destinationCidr().equals(route.destinationCidr()));
      if (!kept) {
        commands.add(
            cmd(
                OnFailure.IGNORE_MISSING,
                "ip",
                "route",
                "del",
                route.destinationCidr(),
                "table",
                tableId));
      }
    }
    commands.addAll(VpnRenderer.cleanup(previous, next, table));
    Set<String> addresses = EdgeRouteRenderer.publicAddresses(previous);
    addresses.removeAll(EdgeRouteRenderer.publicAddresses(next));
    for (String address : addresses) {
      commands.add(
          cmd(
              OnFailure.IGNORE_MISSING,
              "ip",
              "addr",
              "del",
              address + "/32",
              "dev",
              EdgeRouteRenderer.PUBLIC_IFACE));
    }
    for (EdgeSubnetAttachment subnet : previous.subnets()) {
      String dev = NftablesRenderer.deviceName(subnet);
      EdgeSubnetAttachment kept =
          next.subnets().stream()
              .filter(s -> NftablesRenderer.deviceName(s).equals(dev))
              .findFirst()
              .orElse(null);
      if (kept == null) {
        commands.add(cmd(OnFailure.IGNORE_MISSING, "ip", "addr", "flush", "dev", dev));
        commands.add(cmd(OnFailure.IGNORE_MISSING, "ip", "link", "set", dev, "nomaster"));
        commands.add(cmd(OnFailure.IGNORE_MISSING, "ip", "link", "set", dev, "down"));
        if (EdgeLinks.vlan(subnet) != null) {
          commands.add(cmd(OnFailure.IGNORE_MISSING, "ip", "link", "del", dev));
        }
      } else if (!kept.gatewayIp().equals(subnet.gatewayIp())) {
        commands.add(
            cmd(
                OnFailure.IGNORE_MISSING,
                "ip",
                "addr",
                "del",
                subnet.gatewayIp() + "/" + prefix(subnet.cidr()),
                "dev",
                dev));
      }
    }
    if (needsPublicUplink(previous) && !needsPublicUplink(next)) {
      commands.add(
          cmd(
              OnFailure.IGNORE_MISSING,
              "ip",
              "rule",
              "del",
              "pref",
              MARK_RULE_PREF,
              "fwmark",
              tableId,
              "lookup",
              tableId));
    }
    if (next.subnets().isEmpty() && !previous.subnets().isEmpty()) {
      commands.add(
          cmd(OnFailure.IGNORE_MISSING, "ip", "link", "del", EdgeNames.vrf(previous.vpcId())));
    }
    return List.copyOf(commands);
  }

  static boolean needsPublicUplink(EdgeDesiredState state) {
    if (state.subnets().isEmpty()) {
      return false;
    }
    if (!state.floatingIps().isEmpty()
        || !state.natGateways().isEmpty()
        || !state.loadBalancers().isEmpty()
        || !state.vpnTunnels().isEmpty()) {
      return true;
    }
    for (var route : state.routes()) {
      if ("INTERNET_GATEWAY".equals(route.targetType())
          || "NAT_GATEWAY".equals(route.targetType())) {
        return true;
      }
    }
    return false;
  }

  private static DataplaneCommand sysctl(String dev, String key) {
    return sysctl(dev, key, 1);
  }

  private static DataplaneCommand sysctl(String dev, String key, int value) {
    return cmd(OnFailure.REQUIRE, "sysctl", "-w", "net.ipv4.conf." + dev + "." + key + "=" + value);
  }

  private static int prefix(String cidr) {
    if (cidr == null || !cidr.contains("/")) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "subnet CIDR is required");
    }
    String prefix = cidr.substring(cidr.indexOf('/') + 1);
    try {
      int value = Integer.parseInt(prefix);
      if (value < 0 || value > 32) {
        throw new NumberFormatException(prefix);
      }
      return value;
    } catch (NumberFormatException e) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "subnet CIDR prefix is invalid: " + cidr);
    }
  }

  private static DataplaneCommand cmd(OnFailure onFailure, String... argv) {
    return new DataplaneCommand(List.of(argv), onFailure);
  }
}
