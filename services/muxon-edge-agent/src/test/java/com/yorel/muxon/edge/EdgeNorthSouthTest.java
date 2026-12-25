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
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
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

  private static final UUID SUBNET_OTHER = UUID.fromString("44444444-4444-4444-4444-444444444445");

  @TempDir Path temp;

  /**
   * Two VPCs with the same private addresses share one uplink. The names below are the servers: A5
   * is 10.0.1.5 in VPC A, B5 is 10.0.1.5 in VPC B.
   */
  @Test
  void twoVpcsWithTheSameAddressesShareTheUplink() throws Exception {
    assumeTrue(
        commandExists("nft")
            && commandExists("nsenter")
            && commandExists("python3")
            && vrfAllowed());
    assertEquals(0, unshare(sharedUplinkScenario(temp)));
  }

  static String sharedUplinkScenario(Path directory) throws Exception {
    EdgeDesiredState vpcA = vpcA(true);
    EdgeDesiredState vpcB = vpcB();
    Path nft = directory.resolve("muxon.nft");
    Files.writeString(nft, NftablesRenderer.render(List.of(vpcA, vpcB)));
    EdgeDesiredState withoutNat = vpcA(false);
    Path reduced = directory.resolve("muxon-reduced.nft");
    Files.writeString(reduced, NftablesRenderer.render(List.of(withoutNat, vpcB)));
    Path server = directory.resolve("server.py");
    Files.writeString(
        server,
        """
        import socket, sys
        s = socket.socket()
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", int(sys.argv[1])))
        s.listen(16)
        while True:
            c, peer = s.accept()
            c.sendall((sys.argv[2] + " " + peer[0]).encode())
            c.close()
        """);
    Path client = directory.resolve("client.py");
    Files.writeString(
        client,
        """
        import socket, sys
        s = socket.socket()
        s.settimeout(2)
        try:
            s.connect((sys.argv[1], int(sys.argv[2])))
            print(s.recv(100).decode())
        except OSError:
            print("none")
        """);
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\ntrap 'kill $(jobs -p) 2>/dev/null || true' EXIT\n");
    bash.append("SERVER=").append(server).append("\nCLIENT=").append(client).append('\n');
    bash.append(
        """
        expect() { [ "$2" = "$3" ] || { echo "FAILED $1: wanted '$3', got '$2'"; exit 1; }; echo "ok $1"; }
        machine() { unshare --net sleep 120 & PID=$!; sleep 0.3; }
        inside() { local pid=$1; shift; nsenter -t $pid -n "$@"; }
        ask() { inside $1 python3 $CLIENT $2 $3; }
        tenant() { # interface, address prefix, host numbers: one bridge per segment
          ip link add $1 type veth peer name seg
          machine; SEG=$PID
          ip link set seg netns $SEG
          inside $SEG ip link add br0 type bridge
          inside $SEG ip link set br0 up
          inside $SEG ip link set seg master br0
          inside $SEG ip link set seg up
        }
        host() { # name, address, gateway
          machine; eval "$1=$PID"
          inside $SEG ip link add port$PID type veth peer name eth0 netns $PID
          inside $SEG ip link set port$PID master br0
          inside $SEG ip link set port$PID up
          inside $PID ip link set lo up
          inside $PID ip addr add $2/24 dev eth0
          inside $PID ip link set eth0 up
          inside $PID ip route add default via $3
          inside $PID python3 $SERVER 8080 $1 &
        }
        ip link set lo up
        ip link add muxonpub type veth peer name up0
        ip addr add 203.0.113.1/24 dev muxonpub
        ip link set muxonpub up
        machine; WORLD=$PID
        ip link set up0 netns $WORLD
        inside $WORLD ip link set lo up
        # WORLD is the router of the shared segment. It does not pass on what it did not open.
        inside $WORLD sysctl -qw net.ipv4.ip_forward=0
        inside $WORLD ip link add br0 type bridge
        inside $WORLD ip link set br0 up
        inside $WORLD ip link set up0 master br0
        inside $WORLD ip link set up0 up
        inside $WORLD ip addr add 203.0.113.2/24 dev br0
        machine; NEIGHBOUR=$PID
        inside $WORLD ip link add lan type veth peer name eth0 netns $NEIGHBOUR
        inside $WORLD ip link set lan master br0
        inside $WORLD ip link set lan up
        inside $NEIGHBOUR ip addr add 203.0.113.3/24 dev eth0
        inside $NEIGHBOUR ip link set eth0 up
        inside $WORLD ip addr add 198.51.100.1/32 dev lo
        # like a real router, ask for addresses with the address of the shared segment
        inside $WORLD sysctl -qw net.ipv4.conf.all.arp_announce=2
        inside $WORLD python3 $SERVER 443 world &
        python3 $SERVER 22 edge &
        """);
    bash.append("tenant ").append(EdgeNames.iface(SUBNET_A)).append('\n');
    bash.append("host A5 10.0.1.5 10.0.1.1\nhost A6 10.0.1.6 10.0.1.1\n");
    bash.append("tenant ").append(EdgeNames.iface(SUBNET_B)).append('\n');
    bash.append("host A2 10.0.2.5 10.0.2.1\n");
    bash.append("tenant ").append(EdgeNames.iface(SUBNET_OTHER)).append('\n');
    bash.append("host B5 10.0.1.5 10.0.1.1\nhost B6 10.0.1.6 10.0.1.1\n");
    append(bash, DataplaneRenderer.render(vpcA));
    append(bash, DataplaneRenderer.render(vpcB));
    append(bash, DataplaneRenderer.render(vpcA));
    bash.append("nft -f ").append(nft).append("\nnft -f ").append(nft).append("\nsleep 1\n");
    bash.append(
        """
        expect "floating IP reaches VPC A" "$(ask $WORLD 203.0.113.20 8080)" "A5 203.0.113.2"
        expect "floating IP reaches VPC B" "$(ask $WORLD 203.0.113.30 8080)" "B5 203.0.113.2"
        expect "another machine on the segment reaches it" "$(ask $NEIGHBOUR 203.0.113.20 8080)" "A5 203.0.113.3"
        expect "another machine reaches the load balancer" \
          "$(ask $NEIGHBOUR 203.0.113.40 80 | cut -d' ' -f2)" "203.0.113.3"
        expect "floating IP is the source" "$(ask $A5 198.51.100.1 443)" "world 203.0.113.20"
        expect "same address in VPC B has its own" "$(ask $B5 198.51.100.1 443)" "world 203.0.113.30"
        expect "NAT gateway is the source" "$(ask $A6 198.51.100.1 443)" "world 203.0.113.10"
        expect "no NAT means no way out" "$(ask $A2 198.51.100.1 443)" "none"
        expect "subnets of one VPC reach each other" "$(ask $A2 10.0.1.6 8080)" "A6 10.0.2.5"
        expect "VPC B cannot reach VPC A" "$(ask $B5 10.0.2.5 8080)" "none"
        expect "tenants cannot reach the edge itself" "$(ask $A5 203.0.113.1 22)" "none"
        expect "a floating IP does not expose the edge" "$(ask $WORLD 203.0.113.40 22)" "none"
        expect "private addresses are not reachable" \
          "$(inside $WORLD ip route add 10.0.1.0/24 via 203.0.113.1; ask $WORLD 10.0.1.6 8080)" "none"
        seen=$(for i in $(seq 24); do ask $WORLD 203.0.113.40 80; done | sort -u | tr '\\n' ';')
        expect "load balancer uses both targets" "$seen" "B5 203.0.113.2;B6 203.0.113.2;"
        inside $A5 ip addr add 192.0.2.9/32 dev eth0
        inside $A5 ping -c 1 -W 1 -I 192.0.2.9 10.0.2.5 >/dev/null && { echo "FAILED spoofing"; exit 1; }
        echo "ok spoofed source is dropped"
        """);
    append(bash, DataplaneRenderer.render(withoutNat));
    bash.append("nft -f ").append(reduced).append('\n');
    append(bash, DataplaneRenderer.cleanup(vpcA, withoutNat, EdgeNames.tableId(vpcA.vpcId())));
    bash.append(
        """
        expect "removed NAT gateway stops working" "$(ask $A6 198.51.100.1 443)" "none"
        ip addr show dev muxonpub | grep -q 203.0.113.10/32 && { echo "FAILED address stays"; exit 1; }
        expect "the floating IP still works" "$(ask $WORLD 203.0.113.20 8080)" "A5 203.0.113.2"
        """);
    return bash.toString();
  }

  /** The management card is on the same network as the uplink, as on a small site. */
  @Test
  void onlyTheUplinkAnswersForPublicAddresses() throws Exception {
    assumeTrue(
        commandExists("ip")
            && commandExists("nsenter")
            && commandExists("python3")
            && userNamespacesAllowed());
    Path ask = temp.resolve("arp.py");
    Files.writeString(
        ask,
        """
        import socket, sys, time
        s = socket.socket(socket.AF_PACKET, socket.SOCK_RAW, socket.htons(0x0806))
        s.bind(("br0", 0))
        s.settimeout(0.2)
        mac = s.getsockname()[4]
        s.send(b"\\xff" * 6 + mac + bytes.fromhex("08060001080006040001") + mac
               + socket.inet_aton("203.0.113.2") + bytes(6) + socket.inet_aton(sys.argv[1]))
        answers = set()
        end = time.time() + 1
        while time.time() < end:
            try:
                frame = s.recv(100)
            except OSError:
                continue
            if frame[20:22] == b"\\x00\\x02":
                answers.add(frame[22:28].hex(":"))
        print(" ".join(sorted(answers)))
        """);
    // The commands for the uplink only, because not every kernel has VRF devices.
    List<DataplaneCommand> uplink =
        DataplaneRenderer.render(vpcA(true)).stream()
            .filter(
                c ->
                    c.argv().contains("muxonpub") && !c.argv().contains("route")
                        || c.argv().getLast().startsWith("net.ipv4.conf.all."))
            .toList();
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\ntrap 'kill $(jobs -p) 2>/dev/null || true' EXIT\nASK=").append(ask);
    bash.append(
        """

        unshare --net sleep 60 & LAN=$!; sleep 0.3
        lan() { nsenter -t $LAN -n "$@"; }
        lan ip link add br0 type bridge
        lan ip addr add 203.0.113.2/24 dev br0
        lan ip link set br0 up
        for card in eth0 muxonpub; do
          ip link add $card type veth peer name to-$card
          ip link set to-$card netns $LAN
          lan ip link set to-$card master br0
          lan ip link set to-$card up
          ip link set $card up
        done
        ip addr add 203.0.113.1/24 dev eth0
        mac() { ip -o link show $1 | sed 's/.*ether \\([0-9a-f:]*\\).*/\\1/'; }
        """);
    append(bash, uplink);
    bash.append(
        """
        sleep 1
        [ "$(lan python3 $ASK 203.0.113.10)" = "$(mac muxonpub)" ]
        [ "$(lan python3 $ASK 203.0.113.20)" = "$(mac muxonpub)" ]
        [ "$(lan python3 $ASK 203.0.113.1)" = "$(mac eth0)" ]
        """);
    assertEquals(0, unshare(bash.toString()));
  }

  @Test
  void staticRouteUsesUpstreamNextHop() throws Exception {
    assumeTrue(vrfAllowed());
    EdgeDesiredState state = staticRoute();
    String iface = EdgeNames.iface(SUBNET_A);
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\n");
    bash.append("ip link add ").append(iface).append(" type dummy\n");
    bash.append("ip link set ").append(iface).append(" up\n");
    bash.append("ip link add muxonpub type dummy\n");
    bash.append("ip link set muxonpub up\n");
    bash.append("ip addr add 192.168.50.20/24 dev muxonpub\n");
    append(bash, DataplaneRenderer.render(state));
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

  private static void append(StringBuilder bash, List<DataplaneCommand> commands) {
    for (DataplaneCommand command : commands) {
      bash.append(String.join(" ", command.argv())).append(" >/dev/null");
      if (command.onFailure() != OnFailure.REQUIRE) {
        bash.append(" 2>&1 || true");
      }
      bash.append('\n');
    }
  }

  private static EdgeDesiredState vpcA(boolean nat) {
    return EdgeDesiredStateBuilder.build(
        new EdgeVpcSnapshot(
            VPC,
            EDGE,
            1,
            "ON_LINK",
            "203.0.113.2",
            "203.0.113.0/24",
            List.of(
                new SubnetNic(SUBNET_A, "10.0.1.0/24", "10.0.1.1", null),
                new SubnetNic(SUBNET_B, "10.0.2.0/24", "10.0.2.1", null)),
            List.of(new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw")),
            nat
                ? List.of(
                    new NatGateway(
                        UUID.fromString("55555555-5555-5555-5555-555555555555"),
                        SUBNET_A,
                        "203.0.113.10",
                        List.of("10.0.1.0/24")))
                : List.of(),
            List.of(
                new FloatingAssociation(
                    UUID.fromString("66666666-6666-6666-6666-666666666666"),
                    "203.0.113.20",
                    "10.0.1.5",
                    UUID.fromString("77777777-7777-7777-7777-777777777777"))),
            List.of(),
            List.of(),
            List.of()));
  }

  private static EdgeDesiredState vpcB() {
    return EdgeDesiredStateBuilder.build(
        new EdgeVpcSnapshot(
            UUID.fromString("99999999-9999-9999-9999-999999999999"),
            EDGE,
            1,
            "ON_LINK",
            "203.0.113.2",
            "203.0.113.0/24",
            List.of(new SubnetNic(SUBNET_OTHER, "10.0.1.0/24", "10.0.1.1", null)),
            List.of(new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw")),
            List.of(),
            List.of(
                new FloatingAssociation(
                    UUID.fromString("66666666-6666-6666-6666-666666666667"),
                    "203.0.113.30",
                    "10.0.1.5",
                    UUID.fromString("77777777-7777-7777-7777-777777777778"))),
            List.of(),
            List.of(
                new EdgeLoadBalancer(
                    UUID.fromString("88888888-8888-8888-8888-888888888888"),
                    "INTERNET_FACING",
                    "203.0.113.40",
                    List.of(
                        new EdgeListener(
                            "TCP",
                            80,
                            8080,
                            List.of(
                                new EdgeTarget("10.0.1.5", 8080, 1),
                                new EdgeTarget("10.0.1.6", 8080, 2),
                                new EdgeTarget("10.0.1.7", 8080, 0)))))),
            List.of()));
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

  /** True when this kernel can also create the VRF devices the agent relies on. */
  static boolean vrfAllowed() throws Exception {
    if (!commandExists("ip") || !userNamespacesAllowed()) {
      return false;
    }
    return new ProcessBuilder(
                "unshare",
                "--user",
                "--map-root-user",
                "--net",
                "ip",
                "link",
                "add",
                "probe",
                "type",
                "vrf",
                "table",
                "10")
            .start()
            .waitFor()
        == 0;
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
