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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.yorel.muxon.edge.DataplaneRenderer.DataplaneCommand;
import com.yorel.muxon.edge.DataplaneRenderer.OnFailure;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Applies rendered nftables and policy routing inside a fresh network namespace. Operator tables
 * stay in place, and two VPCs with the same CIDR keep separate routes.
 */
class EdgeNamespaceTest {

  @TempDir Path temp;

  @Test
  void nftablesPreservesForeignTablesAndReapplies() throws Exception {
    assumeTrue(commandExists("nft") && userNamespacesAllowed());
    UUID subnet = UUID.fromString("33333333-3333-3333-3333-333333333333");
    EdgeDesiredState state = state(UUID.fromString("11111111-1111-1111-1111-111111111111"), subnet);
    Path script = temp.resolve("muxon.nft");
    Files.writeString(script, NftablesRenderer.render(List.of(state)));
    String iface = EdgeNames.iface(subnet);
    String bash =
        """
        set -eu
        nft add table inet operator
        nft add chain inet operator input '{ type filter hook input priority 0; policy accept; }'
        nft add rule inet operator input counter
        nft -c -f '%s'
        nft -f '%s'
        nft -f '%s'
        nft list table inet operator | grep -q counter
        nft list table inet muxon | grep -q '%s'
        """
            .formatted(script, script, script, iface);
    assertEquals(0, unshare(bash));
  }

  @Test
  void overlappingCidrsStayIsolated() throws Exception {
    assumeTrue(commandExists("ip") && userNamespacesAllowed());
    UUID leftVpc = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    UUID rightVpc = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    UUID leftSubnet = UUID.fromString("11111111-1111-1111-1111-111111111111");
    UUID rightSubnet = UUID.fromString("22222222-2222-2222-2222-222222222222");
    EdgeDesiredState left = state(leftVpc, leftSubnet);
    EdgeDesiredState right = state(rightVpc, rightSubnet);
    String leftDev = EdgeNames.iface(leftSubnet);
    String rightDev = EdgeNames.iface(rightSubnet);
    int leftTable = EdgeNames.tableId(leftVpc);
    int rightTable = EdgeNames.tableId(rightVpc);
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\n");
    bash.append("ip link add ").append(leftDev).append(" type dummy\n");
    bash.append("ip link set ").append(leftDev).append(" up\n");
    bash.append("ip link add ").append(rightDev).append(" type dummy\n");
    bash.append("ip link set ").append(rightDev).append(" up\n");
    appendTwice(bash, DataplaneRenderer.render(left));
    appendTwice(bash, DataplaneRenderer.render(right));
    bash.append("ip route show table ")
        .append(leftTable)
        .append(" | grep -q 'dev ")
        .append(leftDev)
        .append("'\n");
    bash.append("ip route show table ")
        .append(rightTable)
        .append(" | grep -q 'dev ")
        .append(rightDev)
        .append("'\n");
    bash.append("ip route show table ")
        .append(leftTable)
        .append(" | grep -q '")
        .append(rightDev)
        .append("' && exit 1 || true\n");
    assertEquals(0, unshare(bash.toString()));
  }

  private static void appendTwice(StringBuilder bash, List<DataplaneCommand> commands) {
    for (int pass = 0; pass < 2; pass++) {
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
  }

  private static EdgeDesiredState state(UUID vpc, UUID subnet) {
    return new EdgeDesiredState(
        vpc,
        UUID.fromString("22222222-2222-2222-2222-222222222222"),
        1,
        null,
        List.of(new EdgeSubnetAttachment(subnet, "10.0.0.0/24", "10.0.0.1", null)),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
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
    assertTrue(output.isEmpty() || code == 0);
    return code;
  }
}
