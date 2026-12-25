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
package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class EdgeVpnTunnelTest {

  private static final UUID VPC = UUID.randomUUID();
  private static final UUID NODE = UUID.randomUUID();
  private static final UUID TUNNEL = UUID.randomUUID();

  @Test
  void aStateWithoutTunnelsKeepsTheDigestThatOlderAgentsCompute() {
    EdgeDesiredState state =
        new EdgeDesiredState(
            new UUID(0, 1), new UUID(0, 2), 1, null, null, null, null, null, null, null);
    // SHA-256 of "<vpc>|1|" and one "|" for each of the six empty lists.
    assertEquals(
        "0681dc117878cfc71157594aa49344812c42bf4289fee5d233030bf1d588a226",
        EdgeDesiredState.computeDigest(state));
  }

  @Test
  void aNewKeyVersionOrNetworkChangesTheDigestButTheKeyItselfIsNotInIt() {
    String digest = digest(tunnel(1, "first-key", "192.168.1.0/24", "192.168.2.0/24"));
    assertEquals(digest, digest(tunnel(1, "first-key", "192.168.2.0/24", "192.168.1.0/24")));
    assertEquals(digest, digest(tunnel(1, "other-key", "192.168.1.0/24", "192.168.2.0/24")));
    assertNotEquals(digest, digest(tunnel(2, "first-key", "192.168.1.0/24", "192.168.2.0/24")));
    assertNotEquals(digest, digest(tunnel(1, "first-key", "192.168.1.0/24")));
  }

  @Test
  void theKeyIsSentButNotPrinted() {
    EdgeDesiredState state = state(tunnel(1, "first-key", "192.168.1.0/24")).withDigest();
    assertFalse(state.toString().contains("first-key"));
    ObjectMapper mapper = new ObjectMapper();
    EdgeDesiredState copy =
        mapper.readValue(mapper.writeValueAsString(state), EdgeDesiredState.class);
    assertEquals(state, copy);
    assertEquals("first-key", copy.vpnTunnels().get(0).psk());
  }

  @Test
  void aRemoteNetworkWinsOverTheNetworkOfTheUplink() {
    assertTrue(hasUplinkNetwork("192.168.1.0/24"));
    assertFalse(hasUplinkNetwork("203.0.0.0/16"));
  }

  private static boolean hasUplinkNetwork(String remote) {
    return EdgeDesiredStateBuilder.build(
            new EdgeVpcSnapshot(
                VPC,
                NODE,
                1,
                "ON_LINK",
                "203.0.113.1",
                "203.0.113.0/24",
                List.of(),
                List.of(new EdgeVpcSnapshot.RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw")),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(tunnel(1, "first-key", remote))))
        .routes()
        .stream()
        .anyMatch(route -> "ON_LINK".equals(route.targetType()));
  }

  @Test
  void overlappingNetworksAreFound() {
    assertTrue(Ipv4.overlaps("10.0.0.0/8", "10.5.0.0/16"));
    assertTrue(Ipv4.overlaps("10.5.0.0/16", "10.0.0.0/8"));
    assertTrue(Ipv4.overlaps("0.0.0.0/0", "255.255.255.255/32"));
    assertFalse(Ipv4.overlaps("10.0.0.0/24", "10.0.1.0/24"));
  }

  @Test
  void onlyAddressesAndNamesArePeerIds() {
    for (String good : List.of("198.51.100.2", "vpn.example.net", "gw@example.net", "a")) {
      assertTrue(VpnPeerId.isValid(good), good);
    }
    for (String bad : new String[] {null, "", "%any", "a b", "a}", "a\nb", "@", "a=b", "#a"}) {
      assertFalse(VpnPeerId.isValid(bad), bad);
    }
    assertFalse(VpnPeerId.isValid("a".repeat(256)));
  }

  private static String digest(EdgeVpnTunnel tunnel) {
    return EdgeDesiredStateBuilder.contentDigest(state(tunnel));
  }

  private static EdgeDesiredState state(EdgeVpnTunnel tunnel) {
    return EdgeDesiredStateBuilder.build(
        new EdgeVpcSnapshot(
            VPC,
            NODE,
            1,
            null,
            null,
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(tunnel)));
  }

  private static EdgeVpnTunnel tunnel(int keyVersion, String key, String... remote) {
    return new EdgeVpnTunnel(
        TUNNEL,
        "203.0.113.11",
        "198.51.100.2",
        "198.51.100.2",
        List.of("10.0.0.0/16"),
        List.of(remote),
        keyVersion,
        key);
  }
}
