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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.yorel.muxon.edge.DataplaneRenderer.DataplaneCommand;
import com.yorel.muxon.edge.DataplaneRenderer.OnFailure;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredStateBuilder;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.AddressService;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.FloatingAssociation;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.NatGateway;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.SubnetNic;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Route, NAT, floating-IP, and DHCP behavior inside a network namespace. */
class EdgeNorthSouthTest {

  private static final UUID VPC = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID EDGE = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID SUBNET_A = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID SUBNET_B = UUID.fromString("44444444-4444-4444-4444-444444444444");

  @TempDir Path temp;

  @Test
  void routesNatAndFloatingIpsPassTraffic() throws Exception {
    assumeTrue(
        commandExists("ip")
            && commandExists("nft")
            && userNamespacesAllowed()
            && commandExists("nsenter"));
    EdgeDesiredState state = onLink();
    String script = NftablesRenderer.render(List.of(state));
    NftablesRenderer.requireMuxonScoped(script);
    assertTrue(script.contains("dnat to 10.0.1.5"));
    assertTrue(script.contains("snat to 203.0.113.10"));
    assertTrue(script.contains("snat to 203.0.113.20"));
    assertTrue(script.contains("ip saddr != 10.0.1.0/24 drop"));
    assertFalse(script.contains("flush ruleset"));
    Path nft = temp.resolve("muxon.nft");
    Files.writeString(nft, script);
    String ifaceA = EdgeNames.iface(SUBNET_A);
    String ifaceB = EdgeNames.iface(SUBNET_B);
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\n");
    bash.append("trap 'kill $APID $BPID $UPID 2>/dev/null || true' EXIT\n");
    bash.append("ip link add ").append(ifaceA).append(" type veth peer name ten-a\n");
    bash.append("ip link add ").append(ifaceB).append(" type veth peer name ten-b\n");
    bash.append("ip link add muxonpub type veth peer name up-peer\n");
    bash.append("ip link set ").append(ifaceA).append(" up\n");
    bash.append("ip link set ").append(ifaceB).append(" up\n");
    bash.append("ip link set muxonpub up\n");
    bash.append("ip addr add 203.0.113.1/24 dev muxonpub\n");
    bash.append("unshare --net sleep 30 &\nAPID=$!\n");
    bash.append("unshare --net sleep 30 &\nBPID=$!\n");
    bash.append("unshare --net sleep 30 &\nUPID=$!\n");
    bash.append("sleep 0.2\n");
    bash.append("ip link set ten-a netns $APID\n");
    bash.append("ip link set ten-b netns $BPID\n");
    bash.append("ip link set up-peer netns $UPID\n");
    appendIp(bash, DataplaneRenderer.render(state));
    bash.append("nft -c -f '").append(nft).append("'\n");
    bash.append("nft -f '").append(nft).append("'\n");
    bash.append("nft -f '").append(nft).append("'\n");
    bash.append("nsenter -t $APID -n ip link set lo up\n");
    bash.append("nsenter -t $APID -n ip addr add 10.0.1.5/24 dev ten-a\n");
    bash.append("nsenter -t $APID -n ip link set ten-a up\n");
    bash.append("nsenter -t $APID -n ip route add default via 10.0.1.1\n");
    bash.append("nsenter -t $BPID -n ip link set lo up\n");
    bash.append("nsenter -t $BPID -n ip addr add 10.0.2.5/24 dev ten-b\n");
    bash.append("nsenter -t $BPID -n ip link set ten-b up\n");
    bash.append("nsenter -t $BPID -n ip route add default via 10.0.2.1\n");
    bash.append("nsenter -t $UPID -n ip link set lo up\n");
    bash.append("nsenter -t $UPID -n ip addr add 203.0.113.2/24 dev up-peer\n");
    bash.append("nsenter -t $UPID -n ip link set up-peer up\n");
    bash.append("ip route get 192.0.2.5 from 10.0.1.5 iif ")
        .append(ifaceA)
        .append(" | grep -q 'via 10.0.1.8'\n");
    bash.append("nsenter -t $APID -n ping -c 1 -W 2 203.0.113.2\n");
    bash.append("nsenter -t $BPID -n ping -c 1 -W 2 203.0.113.2\n");
    bash.append("nsenter -t $UPID -n ping -c 1 -W 2 203.0.113.20\n");
    bash.append("nsenter -t $APID -n ip addr add 192.0.2.9/32 dev ten-a\n");
    bash.append("nsenter -t $APID -n ping -c 1 -W 1 -I 192.0.2.9 203.0.113.2 && exit 1 || true\n");
    bash.append("nft list table inet muxon | grep -E -q 'packets [1-9]'\n");
    assertEquals(0, unshare(bash.toString()));
  }

  @Test
  void staticRouteUsesUpstreamNextHop() throws Exception {
    assumeTrue(commandExists("ip") && userNamespacesAllowed());
    EdgeDesiredState state = staticRoute();
    String iface = EdgeNames.iface(SUBNET_A);
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\n");
    bash.append("ip link add ").append(iface).append(" type dummy\n");
    bash.append("ip link set ").append(iface).append(" up\n");
    bash.append("ip link add muxonpub type dummy\n");
    bash.append("ip link set muxonpub up\n");
    bash.append("ip addr add 192.168.50.20/24 dev muxonpub\n");
    appendIp(bash, DataplaneRenderer.render(state));
    bash.append("ip route get 1.1.1.1 from 10.0.1.5 iif ")
        .append(iface)
        .append(" | grep -q 'via 192.168.50.1'\n");
    assertEquals(0, unshare(bash.toString()));
  }

  @Test
  void labStaticReturnRouteReachesTheEdge() throws Exception {
    assumeTrue(commandExists("ip") && userNamespacesAllowed() && commandExists("nsenter"));
    String bash =
        """
        set -eu
        ip link add upstream type veth peer name edge
        ip link set upstream up
        unshare --net sleep 30 &
        EPID=$!
        sleep 0.2
        ip link set edge netns $EPID
        ip addr add 192.168.1.1/24 dev upstream
        nsenter -t $EPID -n ip link set edge up
        nsenter -t $EPID -n ip addr add 192.168.1.20/24 dev edge
        ip route add 10.0.0.0/16 via 192.168.1.20 dev upstream
        ip route get 10.0.0.5 from 192.168.1.1 | grep -q 'via 192.168.1.20'
        kill $EPID
        """;
    assertEquals(0, unshare(bash));
  }

  @Test
  void dhcpRendersOnlyEdgeOwnedSubnets() {
    EdgeDesiredState state = onLink();
    String config = NorthSouthNft.dhcpConfig(state);
    assertTrue(config.contains("dhcp-range=10.0.1.10,10.0.1.200,12h"));
    assertFalse(config.contains("10.0.2"));
    String leases =
        """
        1700000000 02:00:00:00:00:01 10.0.1.10 vm-a *
        # comment
        """;
    var observed = DhcpLeaseObserver.observe(leases);
    assertEquals(1, observed.size());
    assertEquals("10.0.1.10", observed.get(0).ipAddress());
    assertEquals("02:00:00:00:00:01", observed.get(0).macAddress());
  }

  private static void appendIp(StringBuilder bash, List<DataplaneCommand> commands) {
    for (DataplaneCommand command : commands) {
      if (!"ip".equals(command.argv().get(0))) {
        continue;
      }
      bash.append(String.join(" ", command.argv()));
      if (command.onFailure() != OnFailure.REQUIRE) {
        bash.append(" || true");
      }
      bash.append('\n');
    }
  }

  private static EdgeDesiredState onLink() {
    return EdgeDesiredStateBuilder.build(
        new EdgeVpcSnapshot(
            VPC,
            EDGE,
            1,
            "ON_LINK",
            null,
            List.of(
                new SubnetNic(SUBNET_A, "10.0.1.0/24", "10.0.1.1", null),
                new SubnetNic(SUBNET_B, "10.0.2.0/24", "10.0.2.1", null)),
            List.of(
                new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw"),
                new RouteEntry("192.0.2.0/24", "INSTANCE", "10.0.1.8")),
            List.of(
                new NatGateway(
                    UUID.fromString("55555555-5555-5555-5555-555555555555"),
                    SUBNET_A,
                    "203.0.113.10",
                    List.of("10.0.1.0/24", "10.0.2.0/24"))),
            List.of(
                new FloatingAssociation(
                    UUID.fromString("66666666-6666-6666-6666-666666666666"),
                    "203.0.113.20",
                    "10.0.1.5",
                    UUID.fromString("77777777-7777-7777-7777-777777777777"))),
            List.of(
                new AddressService(
                    SUBNET_A, "EDGE_DHCP", "10.0.1.0/24", "10.0.1.10", "10.0.1.200", List.of()),
                new AddressService(SUBNET_B, "NONE", "10.0.2.0/24", null, null, List.of())),
            List.of()));
  }

  private static EdgeDesiredState staticRoute() {
    return EdgeDesiredStateBuilder.build(
        new EdgeVpcSnapshot(
            VPC,
            EDGE,
            1,
            "STATIC_ROUTE",
            "192.168.50.1",
            List.of(new SubnetNic(SUBNET_A, "10.0.1.0/24", "10.0.1.1", null)),
            List.of(new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw")),
            List.of(),
            List.of(),
            List.of(new AddressService(SUBNET_A, "EXTERNAL", "10.0.1.0/24", null, null, List.of())),
            List.of()));
  }

  /**
   * True when this host lets an unprivileged user create a network namespace. Hardened hosts, such
   * as Ubuntu 24.04 CI runners, block it.
   */
  private static boolean userNamespacesAllowed() throws Exception {
    if (!commandExists("unshare")) {
      return false;
    }
    Process process =
        new ProcessBuilder("unshare", "--user", "--map-root-user", "--net", "true")
            .redirectErrorStream(true)
            .start();
    process.getInputStream().readAllBytes();
    return process.waitFor() == 0;
  }

  private static boolean commandExists(String name) throws Exception {
    Process process = new ProcessBuilder("bash", "-lc", "command -v " + name).start();
    return process.waitFor() == 0;
  }

  private static int unshare(String bash) throws Exception {
    Process process =
        new ProcessBuilder("unshare", "--user", "--map-root-user", "--net", "bash", "-c", bash)
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes());
    int code = process.waitFor();
    if (code != 0) {
      throw new AssertionError(output);
    }
    return code;
  }
}
