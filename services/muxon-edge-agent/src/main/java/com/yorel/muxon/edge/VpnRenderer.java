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
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * Site-to-site IPsec tunnels: an XFRM interface in the VRF of the VPC, and the strongSwan
 * connection that belongs to it.
 *
 * <p>The XFRM interface id is the routing table id of the VPC. It ties the IPsec policies to one
 * interface, so two VPCs can use the same private networks on both ends.
 */
final class VpnRenderer {

  /**
   * Default route for the tunnel packets themselves. They come from an address of the edge machine,
   * and its main table usually sends them out of the management network. VPC tables start at 1000.
   */
  static final String UPLINK_TABLE = "999";

  static final String SOURCE_RULE_PREF = "890";

  /** Leaves room for the ESP, UDP, and outer IP headers on a 1500 byte uplink. */
  static final int MTU = 1400;

  static final int MSS = MTU - 40;

  private static final String IKE_PROPOSALS =
      "aes256gcm16-prfsha384-ecp384,aes256-sha256-ecp256,aes256-sha256-modp2048,"
          + "aes128-sha256-modp2048";

  /**
   * The last two have no forward secrecy. Without them, a gateway that does not offer it connects,
   * because the first network needs no key exchange of its own, and then fails for the second
   * network and at the first renewal of the keys.
   */
  private static final String ESP_PROPOSALS =
      "aes256gcm16-ecp384,aes256-sha256-ecp256,aes256-sha256-modp2048,aes128-sha256-modp2048,"
          + "aes256gcm16,aes256-sha256";

  private VpnRenderer() {}

  /** The tunnels to install. A VPC without a subnet on this edge has none. */
  static List<EdgeVpnTunnel> tunnels(EdgeDesiredState state) {
    return state == null || state.subnets().isEmpty() ? List.of() : state.vpnTunnels();
  }

  /** Name of the interface and of the strongSwan connection. */
  static String name(UUID tunnelId) {
    return "mxv" + EdgeNames.suffix(tunnelId);
  }

  static List<DataplaneCommand> render(EdgeDesiredState state, int table) {
    List<DataplaneCommand> commands = new ArrayList<>();
    String vrf = EdgeNames.vrf(state.vpcId());
    String uplink = EdgeRouteRenderer.PUBLIC_IFACE;
    for (EdgeVpnTunnel tunnel : tunnels(state)) {
      String dev = name(tunnel.tunnelId());
      commands.add(
          command(
              OnFailure.IGNORE_EXISTS,
              "ip link add " + dev + " type xfrm dev " + uplink + " if_id " + table));
      commands.add(command(OnFailure.REQUIRE, "ip link set " + dev + " mtu " + MTU));
      commands.add(command(OnFailure.REQUIRE, "ip link set " + dev + " master " + vrf));
      commands.add(command(OnFailure.REQUIRE, "ip link set " + dev + " up"));
      commands.add(command(OnFailure.REQUIRE, "sysctl -w net.ipv4.conf." + dev + ".forwarding=1"));
      for (String cidr : tunnel.remoteCidrs()) {
        commands.add(
            command(
                OnFailure.REQUIRE, "ip route replace " + cidr + " dev " + dev + " table " + table));
      }
      String hop = state.uplink() == null ? null : state.uplink().nextHop();
      commands.add(
          command(
              OnFailure.REQUIRE,
              "ip route replace default "
                  + (hop == null ? "dev " + uplink : "via " + hop + " dev " + uplink + " onlink")
                  + " table "
                  + UPLINK_TABLE));
      commands.add(command(OnFailure.IGNORE_EXISTS, "ip rule add " + sourceRule(tunnel)));
    }
    return commands;
  }

  /** Removes tunnels, routes, and rules that the next generation no longer has. */
  static List<DataplaneCommand> cleanup(
      EdgeDesiredState previous, EdgeDesiredState next, int table) {
    List<DataplaneCommand> commands = new ArrayList<>();
    for (EdgeVpnTunnel old : tunnels(previous)) {
      String dev = name(old.tunnelId());
      EdgeVpnTunnel kept =
          tunnels(next).stream()
              .filter(tunnel -> tunnel.tunnelId().equals(old.tunnelId()))
              .findFirst()
              .orElse(null);
      if (kept == null) {
        commands.add(command(OnFailure.IGNORE_MISSING, "ip link del " + dev));
      } else {
        for (String cidr : old.remoteCidrs()) {
          if (!kept.remoteCidrs().contains(cidr)) {
            commands.add(
                command(
                    OnFailure.IGNORE_MISSING,
                    "ip route del " + cidr + " dev " + dev + " table " + table));
          }
        }
      }
      if (tunnels(next).stream().noneMatch(tunnel -> tunnel.localIp().equals(old.localIp()))) {
        commands.add(command(OnFailure.IGNORE_MISSING, "ip rule del " + sourceRule(old)));
      }
    }
    return commands;
  }

  /** The complete strongSwan configuration of this edge: every tunnel of every VPC. */
  static String swanctl(List<EdgeDesiredState> states, ToIntFunction<UUID> tables) {
    StringBuilder connections = new StringBuilder("connections {\n");
    StringBuilder secrets = new StringBuilder("secrets {\n");
    for (EdgeDesiredState state : states) {
      for (EdgeVpnTunnel tunnel : tunnels(state)) {
        connection(connections, tunnel, tables.applyAsInt(state.vpcId()));
        String secret =
            Base64.getEncoder().encodeToString(tunnel.psk().getBytes(StandardCharsets.UTF_8));
        secrets.append(
            """
              ike-%s {
                id-local = %s
                id-remote = %s
                secret = 0s%s
              }
            """
                .formatted(name(tunnel.tunnelId()), tunnel.localIp(), tunnel.peerId(), secret));
      }
    }
    return connections.append("}\n").append(secrets).append("}\n").toString();
  }

  /**
   * One child for each remote network, because many gateways accept only one network pair per
   * child.
   */
  private static void connection(StringBuilder script, EdgeVpnTunnel tunnel, int interfaceId) {
    script.append(
        """
          %s {
            version = 2
            local_addrs = %s
            remote_addrs = %s
            proposals = %s
            mobike = no
            dpd_delay = 15s
            keyingtries = 0
            unique = replace
            if_id_in = %d
            if_id_out = %d
            local {
              auth = psk
              id = %s
            }
            remote {
              auth = psk
              id = %s
            }
            children {
        """
            .formatted(
                connection(tunnel),
                tunnel.localIp(),
                tunnel.peerIp(),
                IKE_PROPOSALS,
                interfaceId,
                interfaceId,
                tunnel.localIp(),
                tunnel.peerId()));
    for (String remote : new TreeSet<>(tunnel.remoteCidrs())) {
      script.append(
          """
                %s {
                  local_ts = %s
                  remote_ts = %s
                  esp_proposals = %s
                  start_action = trap|start
                  close_action = trap
                  dpd_action = restart
                }
          """
              .formatted(
                  child(tunnel, remote),
                  String.join(",", tunnel.localCidrs()),
                  remote,
                  ESP_PROPOSALS));
    }
    script.append("    }\n  }\n");
  }

  /**
   * A new key gives the connection a new name. strongSwan then closes the old one, which would
   * otherwise stay up with the old key.
   */
  static String connection(EdgeVpnTunnel tunnel) {
    return name(tunnel.tunnelId()) + "-key" + tunnel.pskVersion();
  }

  static String child(EdgeVpnTunnel tunnel, String remoteCidr) {
    return name(tunnel.tunnelId()) + "-" + remoteCidr.replace('.', '-').replace('/', '_');
  }

  private static String sourceRule(EdgeVpnTunnel tunnel) {
    return "pref " + SOURCE_RULE_PREF + " from " + tunnel.localIp() + " lookup " + UPLINK_TABLE;
  }

  private static DataplaneCommand command(OnFailure onFailure, String line) {
    return new DataplaneCommand(List.of(line.split(" ")), onFailure);
  }
}
