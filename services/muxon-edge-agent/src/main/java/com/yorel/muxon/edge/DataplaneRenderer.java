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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Per-VPC VRF, connected routes, and policy rules.
 *
 * <p>Each VPC owns one routing table and one VRF. Overlapping tenant CIDRs stay isolated because
 * a packet is forwarded only inside the VRF selected by its ingress interface. Commands never
 * flush the main table or any other VRF.
 */
public final class DataplaneRenderer {

  public enum OnFailure {
    REQUIRE,
    IGNORE_EXISTS,
    IGNORE_MISSING
  }

  public record DataplaneCommand(List<String> argv, OnFailure onFailure) {}

  private DataplaneRenderer() {}

  public static List<DataplaneCommand> render(EdgeDesiredState state) {
    if (state == null || state.vpcId() == null) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "vpcId is required");
    }
    int table = uniqueTable(state.vpcId(), Set.of());
    return render(state, table);
  }

  /** {@code reservedTables} are ids already assigned to other VPCs in this generation. */
  public static List<DataplaneCommand> render(EdgeDesiredState state, Set<Integer> reservedTables) {
    int table = uniqueTable(state.vpcId(), reservedTables == null ? Set.of() : reservedTables);
    return render(state, table);
  }

  public static int tableFor(UUID vpcId, Set<Integer> reservedTables) {
    return uniqueTable(vpcId, reservedTables == null ? Set.of() : reservedTables);
  }

  private static List<DataplaneCommand> render(EdgeDesiredState state, int table) {
    String vrf = EdgeNames.vrf(state.vpcId());
    List<DataplaneCommand> commands = new ArrayList<>();
    commands.add(
        cmd(
            OnFailure.IGNORE_EXISTS,
            "ip",
            "link",
            "add",
            vrf,
            "type",
            "vrf",
            "table",
            Integer.toString(table)));
    commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", vrf, "up"));
    int index = 0;
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      String dev = NftablesRenderer.deviceName(subnet);
      int prefix = prefix(subnet.cidr());
      int pref = EdgeNames.rulePref(subnet.subnetId()) + index;
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", dev, "master", vrf));
      commands.add(
          cmd(
              OnFailure.REQUIRE,
              "ip",
              "addr",
              "replace",
              subnet.gatewayIp() + "/" + prefix,
              "dev",
              dev));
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
              Integer.toString(table)));
      commands.add(cmd(OnFailure.IGNORE_MISSING, "ip", "rule", "del", "pref", Integer.toString(pref)));
      commands.add(
          cmd(
              OnFailure.IGNORE_EXISTS,
              "ip",
              "rule",
              "add",
              "iif",
              dev,
              "lookup",
              Integer.toString(table),
              "pref",
              Integer.toString(pref)));
      commands.add(
          cmd(
              OnFailure.REQUIRE,
              "sysctl",
              "-w",
              "net.ipv4.conf." + dev + ".forwarding=1"));
      index++;
    }
    if (needsPublicUplink(state)) {
      String pub = EdgeRouteRenderer.PUBLIC_IFACE;
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", pub, "master", vrf));
      commands.add(cmd(OnFailure.REQUIRE, "ip", "link", "set", pub, "up"));
    }
    commands.addAll(EdgeRouteRenderer.render(state, table));
    return List.copyOf(commands);
  }

  private static boolean needsPublicUplink(EdgeDesiredState state) {
    if (!state.floatingIps().isEmpty() || !state.natGateways().isEmpty()) {
      return true;
    }
    for (var route : state.routes()) {
      if ("INTERNET_GATEWAY".equals(route.targetType()) || "NAT_GATEWAY".equals(route.targetType())) {
        return true;
      }
    }
    return false;
  }

  private static int uniqueTable(UUID vpcId, Set<Integer> reserved) {
    int table = EdgeNames.tableId(vpcId);
    Set<Integer> taken = new HashSet<>(reserved);
    while (taken.contains(table)) {
      table++;
    }
    return table;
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
