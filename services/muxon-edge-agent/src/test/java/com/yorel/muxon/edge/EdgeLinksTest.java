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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EdgeLinksTest {

  private static final UUID SUBNET = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final String NAME = EdgeNames.iface(SUBNET);
  private static final String LINKS =
      """
      1: lo: <LOOPBACK,UP> mtu 65536 qdisc noqueue\\    link/loopback 00:00:00:00:00:00 brd 0
      5: mxabcdef@ens20: <BROADCAST> mtu 1500\\    link/ether bc:24:11:00:00:02 brd ff:ff
      3: ens19: <BROADCAST> mtu 1500 qdisc noop\\    link/ether bc:24:11:00:00:01 brd ff:ff
      4: ens20: <BROADCAST> mtu 1500 qdisc noop\\    link/ether bc:24:11:00:00:02 brd ff:ff
      """;

  private final List<String> calls = new ArrayList<>();
  private boolean named = false;

  private final EdgeLinks links =
      new EdgeLinks(
          (argv, stdin) -> {
            calls.add(String.join(" ", argv));
            if (argv.contains("dev")) {
              return new CommandRunner.Result(named ? 0 : 1, "", "");
            }
            return new CommandRunner.Result(0, argv.contains("show") ? LINKS : "", "");
          });

  @Test
  void dedicatedNicIsRenamedByMac() {
    links.prepare(state("mac=BC:24:11:00:00:01"));
    assertTrue(calls.contains("ip link set ens19 name " + NAME), calls.toString());
  }

  @Test
  void trunkNicGetsAVlanInterface() {
    links.prepare(state("mac=BC:24:11:00:00:02,vlan=120"));
    assertTrue(
        calls.contains("ip link add link ens20 name " + NAME + " type vlan id 120"),
        calls.toString());
  }

  @Test
  void namedInterfaceIsLeftAlone() {
    named = true;
    links.prepare(state("mac=BC:24:11:00:00:01"));
    assertEquals(1, calls.size());
  }

  @Test
  void missingNicFailsTheApplySoItIsRetried() {
    EdgeAgentException error =
        assertThrows(EdgeAgentException.class, () -> links.prepare(state("mac=BC:24:11:00:00:09")));
    assertEquals(EdgeAgentException.Reason.APPLY_FAILED, error.reason());
  }

  private static EdgeDesiredState state(String attachment) {
    return new EdgeDesiredState(
        UUID.fromString("11111111-1111-1111-1111-111111111111"),
        UUID.fromString("22222222-2222-2222-2222-222222222222"),
        1,
        null,
        List.of(new EdgeSubnetAttachment(SUBNET, "10.0.0.0/24", "10.0.0.1", attachment)),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }
}
