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

/**
 * Renders nftables text that touches only {@code table inet muxon}.
 *
 * <p>The script flushes the Muxon forward chain and re-adds rules. It never flushes the ruleset
 * or any operator table. Applying it twice yields the same chain contents.
 */
public final class NftablesRenderer {

  private NftablesRenderer() {}

  public static String render(List<EdgeDesiredState> states) {
    StringBuilder script = new StringBuilder();
    script.append("add table inet muxon\n");
    script.append(
        "add chain inet muxon forward { type filter hook forward priority 10; policy accept; }\n");
    script.append("flush chain inet muxon forward\n");
    script.append("add rule inet muxon forward ct state established,related accept\n");
    List<IfaceVpc> ifaces = ifaces(states);
    for (IfaceVpc left : ifaces) {
      for (IfaceVpc right : ifaces) {
        if (left.vpc.equals(right.vpc)) {
          continue;
        }
        script
            .append("add rule inet muxon forward iifname \"")
            .append(left.iface)
            .append("\" oifname \"")
            .append(right.iface)
            .append("\" drop\n");
      }
    }
    NorthSouthNft.forwardGuards(script, states);
    for (IfaceVpc iface : ifaces) {
      script
          .append("add rule inet muxon forward iifname \"")
          .append(iface.iface)
          .append("\" accept\n");
    }
    NorthSouthNft.nat(script, states);
    return script.toString();
  }

  /** Rejects a script that would flush or rewrite anything outside {@code inet muxon}. */
  public static void requireMuxonScoped(String script) {
    if (script == null || script.isBlank()) {
      throw new EdgeAgentException(EdgeAgentException.Reason.INVALID, "empty nftables script");
    }
    if (script.toLowerCase().contains("flush ruleset")) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.INVALID, "refusing to flush the nftables ruleset");
    }
    for (String raw : script.split("\n")) {
      String line = raw.trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      if (!line.contains("inet muxon")) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID,
            "nftables line is outside the muxon table: " + line);
      }
      if (line.startsWith("flush") && !line.startsWith("flush chain inet muxon ")) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "refusing to flush a non-Muxon chain: " + line);
      }
    }
  }

  private static List<IfaceVpc> ifaces(List<EdgeDesiredState> states) {
    List<IfaceVpc> ifaces = new ArrayList<>();
    if (states == null) {
      return ifaces;
    }
    for (EdgeDesiredState state : states) {
      if (state == null || state.vpcId() == null) {
        continue;
      }
      for (EdgeSubnetAttachment subnet : state.subnets()) {
        String name = deviceName(subnet);
        ifaces.add(new IfaceVpc(state.vpcId().toString(), name));
      }
    }
    return ifaces;
  }

  static String deviceName(EdgeSubnetAttachment subnet) {
    String attached = subnet.providerAttachment();
    if (attached != null && attached.matches("[a-z][a-z0-9]{0,14}")) {
      return attached;
    }
    return EdgeNames.iface(subnet.subnetId());
  }

  private record IfaceVpc(String vpc, String iface) {}
}
