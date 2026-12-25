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
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * Renders nftables text that touches only {@code table inet muxon}.
 *
 * <p>The script replaces the whole Muxon table in one transaction, so traffic never sees a partial
 * rule set. It never flushes the ruleset or any operator table.
 *
 * <p>Each VPC has one number, its routing table id. The same number is its conntrack zone, so two
 * VPCs can use the same private addresses, and its connection mark, so return traffic from the
 * shared uplink is routed back into the right VPC.
 */
public final class NftablesRenderer {

  private NftablesRenderer() {}

  public static String render(List<EdgeDesiredState> states) {
    return render(states, EdgeNames::tableId);
  }

  public static String render(List<EdgeDesiredState> states, ToIntFunction<UUID> tables) {
    List<EdgeDesiredState> active = new ArrayList<>();
    if (states != null) {
      for (EdgeDesiredState state : states) {
        if (state != null && state.vpcId() != null && !state.subnets().isEmpty()) {
          active.add(state);
        }
      }
    }
    StringBuilder script = new StringBuilder();
    script.append("add table inet muxon\n");
    script.append("delete table inet muxon\n");
    script.append("add table inet muxon\n");
    chain(script, "zones", "filter", "prerouting", -300);
    chain(script, "classify", "filter", "prerouting", -150);
    chain(script, "prerouting", "nat", "prerouting", -100);
    chain(script, "input", "filter", "input", 10);
    chain(script, "mss", "filter", "forward", -150);
    chain(script, "forward", "filter", "forward", 10);
    chain(script, "postrouting", "nat", "postrouting", 100);
    rule(script, "forward", "ct state established,related accept");
    for (EdgeDesiredState state : active) {
      NorthSouthNft.render(script, state, tables.applyAsInt(state.vpcId()));
    }
    String uplink = "iifname \"" + EdgeRouteRenderer.PUBLIC_IFACE + "\"";
    rule(script, "classify", uplink + " ct mark != 0 meta mark set ct mark");
    rule(script, "forward", uplink + " drop");
    rule(script, "forward", "oifname \"" + EdgeRouteRenderer.PUBLIC_IFACE + "\" drop");
    return script.toString();
  }

  static void rule(StringBuilder script, String chain, String body) {
    script.append("add rule inet muxon ").append(chain).append(' ').append(body).append('\n');
  }

  private static void chain(
      StringBuilder script, String name, String type, String hook, int priority) {
    script
        .append("add chain inet muxon ")
        .append(name)
        .append(" { type ")
        .append(type)
        .append(" hook ")
        .append(hook)
        .append(" priority ")
        .append(priority)
        .append("; policy accept; }\n");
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
            EdgeAgentException.Reason.INVALID, "nftables line is outside the muxon table: " + line);
      }
      if (line.startsWith("flush") && !line.startsWith("flush chain inet muxon ")) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.INVALID, "refusing to flush a non-Muxon chain: " + line);
      }
    }
  }

  static String deviceName(EdgeSubnetAttachment subnet) {
    String attached = subnet.providerAttachment();
    if (attached != null && attached.matches("[a-z][a-z0-9]{0,14}")) {
      return attached;
    }
    return EdgeNames.iface(subnet.subnetId());
  }
}
