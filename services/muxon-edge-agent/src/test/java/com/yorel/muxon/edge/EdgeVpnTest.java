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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import com.yorel.muxon.providers.network.EdgeDesiredStateBuilder;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.SubnetNic;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** IPsec tunnels: interface, routes, firewall, and the configuration given to strongSwan. */
class EdgeVpnTest {

  private static final UUID VPC = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID SUBNET = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID TUNNEL = UUID.fromString("99999999-9999-9999-9999-999999999999");
  private static final String DEV = VpnRenderer.name(TUNNEL);
  private static final String KEY = "s3cret\"} connections {";

  @TempDir Path directory;

  private final Runner runner = new Runner();

  @Test
  void aTunnelGetsItsInterfaceAndItsRoutesInsideTheVrfOfTheVpc() {
    int table = EdgeNames.tableId(VPC);
    List<String> commands = commands(DataplaneRenderer.render(state(1, tunnel(1))));

    assertTrue(commands.contains("ip link add " + DEV + " type xfrm dev muxonpub if_id " + table));
    assertTrue(commands.contains("ip link set " + DEV + " master " + EdgeNames.vrf(VPC)));
    assertTrue(commands.contains("ip route replace 192.168.1.0/24 dev " + DEV + " table " + table));
    assertTrue(commands.contains("ip addr replace 203.0.113.11/32 dev muxonpub"));
    // The packets of the tunnel itself must not follow the management route of the machine.
    assertTrue(
        commands.contains(
            "ip route replace default via 203.0.113.1 dev muxonpub onlink table 999"));
    assertTrue(commands.contains("ip rule add pref 890 from 203.0.113.11 lookup 999"));
  }

  @Test
  void theEdgeOwnsTheVpnAddressEvenWhenTheRouterOwnsTheOthers() {
    EdgeDesiredState routed = state(1, "STATIC_ROUTE", tunnel(1));
    assertTrue(
        commands(DataplaneRenderer.render(routed))
            .contains("ip addr replace 203.0.113.11/32 dev muxonpub"));
  }

  @Test
  void onlyThePeerReachesTheVpnPortsAndTunnelTrafficStaysInTheZoneOfTheVpc() {
    String script = NftablesRenderer.render(List.of(state(1, tunnel(1))));
    int mark = EdgeNames.tableId(VPC);
    String peer = "iifname \"muxonpub\" ip saddr 198.51.100.2 ip daddr 203.0.113.11 ";

    int accept = script.indexOf(peer + "udp dport { 500, 4500 } accept");
    int drop = script.indexOf("ip daddr { 203.0.113.11 } ip protocol != icmp drop");
    assertTrue(accept > 0 && accept < drop, script);
    assertTrue(script.contains(peer + "ip protocol esp accept"));
    int both = script.indexOf("ip daddr { 192.168.1.0/24, 192.168.2.0/24 } ct zone set " + mark);
    int general = script.indexOf("ct original zone set " + mark);
    assertTrue(both > 0 && both < general, script);
    assertTrue(script.contains("iifname \"" + DEV + "\" ct zone set " + mark));
    assertTrue(script.contains("oifname \"" + DEV + "\" tcp flags syn tcp option maxseg"));
    NftablesRenderer.requireMuxonScoped(script);
  }

  @Test
  void theKeyCannotBreakOutOfTheStrongSwanConfiguration() {
    String config = VpnRenderer.swanctl(List.of(state(1, tunnel(1))), EdgeNames::tableId);
    assertFalse(config.contains("s3cret"));
    assertTrue(config.contains("secret = 0sczNjcmV0"));
    assertTrue(config.contains("if_id_in = " + EdgeNames.tableId(VPC)));
    assertTrue(config.contains("id-remote = branch.example.net"));
    assertTrue(config.contains(DEV + "-192-168-1-0_24 {"));
    // A gateway without forward secrecy must also match, or the second network never connects.
    assertTrue(config.contains(",aes256gcm16,aes256-sha256\n"));
    assertTrue(config.contains(DEV + "-192-168-2-0_24 {"));
    assertEquals(
        config.chars().filter(c -> c == '{').count(), config.chars().filter(c -> c == '}').count());
  }

  @Test
  void theKeyIsOnlyOnDiskWhileItIsLoaded() throws Exception {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));

    assertTrue(runner.loaded.getLast().contains(DEV));
    assertEquals("rw-------", runner.permissions);
    try (var files = Files.list(directory)) {
      assertEquals(0, files.count());
    }
    assertFalse(state(1, tunnel(1)).toString().contains(KEY));
  }

  @Test
  void nothingChangesWhenStrongSwanDoesNotAnswer() {
    runner.failing = "--stats";
    EdgeAgentException error =
        assertThrows(EdgeAgentException.class, () -> service().apply("cp", state(1, tunnel(1))));
    assertEquals(EdgeAgentException.Reason.APPLY_FAILED, error.reason());
    assertTrue(error.getMessage().endsWith("connection refused"), error.getMessage());
    assertTrue(runner.calls.stream().noneMatch(call -> call.startsWith("ip ")));
  }

  @Test
  void aVpcWithoutATunnelDoesNotNeedStrongSwan() {
    EdgeAgentService service = service();
    service.apply("cp", state(1));
    assertEquals(List.of(), service.observeTunnels("cp"));
    assertTrue(runner.calls.stream().noneMatch(call -> call.startsWith("swanctl")));
  }

  @Test
  void aRemovedTunnelIsUnloadedAndItsInterfaceIsDeleted() {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));
    runner.calls.clear();
    service.apply("cp", state(2));

    assertFalse(runner.loaded.getLast().contains(DEV));
    assertTrue(runner.calls.contains("ip link del " + DEV));
    assertTrue(runner.calls.contains("ip rule del pref 890 from 203.0.113.11 lookup 999"));
    assertTrue(runner.calls.contains("ip addr del 203.0.113.11/32 dev muxonpub"));
  }

  @Test
  void anOtherwiseChangedVpcDoesNotDisturbTheTunnel() {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));
    runner.calls.clear();
    service.apply("cp", state(2, tunnel(1)));
    assertTrue(runner.calls.stream().noneMatch(call -> call.startsWith("swanctl")));
    service.apply("cp", state(3, tunnel(2)));
    assertTrue(runner.calls.stream().anyMatch(call -> call.startsWith("swanctl --load-all")));
  }

  @Test
  void aTunnelIsUpWhenEveryRemoteNetworkIsConnected() {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));
    runner.connections = DEV + "-key1 {";
    runner.associations = sa("192-168-1-0_24", "INSTALLED") + sa("192-168-2-0_24", "INSTALLED");
    assertEquals(List.of(new EdgeTunnelState(TUNNEL, true)), service.observeTunnels("cp"));

    runner.associations = sa("192-168-1-0_24", "INSTALLED") + sa("192-168-2-0_24", "CREATED");
    assertEquals(List.of(new EdgeTunnelState(TUNNEL, false)), service.observeTunnels("cp"));
    assertThrows(EdgeAgentException.class, () -> service.observeTunnels("intruder"));
  }

  @Test
  void aNetworkThatWaitsForItsFirstPacketIsConnected() {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));
    runner.connections = DEV + "-key1 {";
    runner.associations = sa("192-168-1-0_24", "REKEYING");
    service.observeTunnels("cp");
    assertTrue(runner.calls.stream().noneMatch(call -> call.contains("--initiate")));

    runner.associations = DEV + "-key1 {uniqueid=1 state=ESTABLISHED child-sas {";
    runner.associations += sa("192-168-1-0_24", "REKEYING");
    runner.afterStart = runner.associations + sa("192-168-2-0_24", "INSTALLED");
    assertEquals(List.of(new EdgeTunnelState(TUNNEL, true)), service.observeTunnels("cp"));
    assertEquals(
        List.of(
            "swanctl --initiate --ike "
                + (DEV + "-key1 --child " + DEV + "-192-168-2-0_24 --timeout 1")),
        runner.calls.stream().filter(call -> call.contains("--initiate")).toList());
  }

  @Test
  void aRestartedStrongSwanGetsTheTunnelsAgain() {
    EdgeAgentService service = service();
    service.apply("cp", state(1, tunnel(1)));
    int loads = runner.loaded.size();
    runner.connections = "";
    service.observeTunnels("cp");
    assertEquals(loads + 1, runner.loaded.size());
  }

  @Test
  void valuesThatCouldChangeTheConfigurationAreRejected() {
    for (EdgeVpnTunnel bad :
        List.of(
            new EdgeVpnTunnel(
                TUNNEL,
                "203.0.113.11",
                "198.51.100.2",
                "x }",
                List.of("10.0.0.0/16"),
                List.of("192.168.1.0/24"),
                1,
                KEY),
            new EdgeVpnTunnel(
                TUNNEL,
                "203.0.113.11",
                "%any",
                "peer",
                List.of("10.0.0.0/16"),
                List.of("192.168.1.0/24"),
                1,
                KEY),
            new EdgeVpnTunnel(
                TUNNEL,
                "203.0.113.11",
                "198.51.100.2",
                "peer",
                List.of("10.0.0.0/16"),
                List.of("192.168.1.0/24 }"),
                1,
                KEY),
            new EdgeVpnTunnel(
                TUNNEL,
                "203.0.113.11",
                "198.51.100.2",
                "peer",
                List.of("10.0.0.0/16"),
                List.of("192.168.1.0/24"),
                1,
                null))) {
      EdgeAgentException error =
          assertThrows(EdgeAgentException.class, () -> service().apply("cp", state(1, bad)));
      assertEquals(EdgeAgentException.Reason.INVALID, error.reason());
    }
    assertTrue(runner.calls.isEmpty());
  }

  private static String sa(String child, String state) {
    String name = DEV + "-" + child;
    return name + "-7 {name=" + name + " uniqueid=7 reqid=1 state=" + state + " mode=TUNNEL} ";
  }

  private EdgeAgentService service() {
    return new EdgeAgentService(
        new EdgeIdentityGate(Set.of("cp")),
        new GenerationStore(),
        new NftablesApplicator(runner),
        new DataplaneApplicator(runner),
        new EdgeLinks(runner),
        new VpnApplicator(runner, directory));
  }

  private static EdgeVpnTunnel tunnel(int keyVersion) {
    return new EdgeVpnTunnel(
        TUNNEL,
        "203.0.113.11",
        "198.51.100.2",
        "branch.example.net",
        List.of("10.20.0.0/16"),
        List.of("192.168.2.0/24", "192.168.1.0/24"),
        keyVersion,
        KEY);
  }

  private static EdgeDesiredState state(long generation, EdgeVpnTunnel... tunnels) {
    return state(generation, "ON_LINK", tunnels);
  }

  private static EdgeDesiredState state(long generation, String mode, EdgeVpnTunnel... tunnels) {
    return EdgeDesiredStateBuilder.build(
            new EdgeVpcSnapshot(
                VPC,
                UUID.fromString("22222222-2222-2222-2222-222222222222"),
                1,
                mode,
                "203.0.113.1",
                null,
                List.of(new SubnetNic(SUBNET, "10.20.1.0/24", "10.20.1.1", null)),
                List.of(new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", null)),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(tunnels)))
        .withGeneration(generation);
  }

  private static List<String> commands(List<DataplaneRenderer.DataplaneCommand> commands) {
    return commands.stream().map(command -> String.join(" ", command.argv())).toList();
  }

  /** Answers like the system tools, and keeps what strongSwan was given. */
  private static final class Runner implements CommandRunner {
    private final List<String> calls = new ArrayList<>();
    private final List<String> loaded = new ArrayList<>();
    private String permissions;
    private String connections = "";
    private String associations = "";
    private String afterStart = "";
    private String failing = "-";

    @Override
    public Result run(List<String> argv, String stdin) {
      calls.add(String.join(" ", argv));
      if (argv.contains(failing)) {
        return new Result(1, "", "plugin 'x': failed to load\nconnection refused\n");
      }
      if (argv.contains("--load-all")) {
        try {
          Path file = Path.of(argv.getLast());
          loaded.add(Files.readString(file));
          permissions =
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(file));
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }
      if (argv.contains("--initiate")) {
        associations = afterStart;
      }
      if (argv.contains("--list-conns")) {
        return new Result(0, connections, "");
      }
      return new Result(0, argv.contains("--list-sas") ? associations : "", "");
    }
  }
}
