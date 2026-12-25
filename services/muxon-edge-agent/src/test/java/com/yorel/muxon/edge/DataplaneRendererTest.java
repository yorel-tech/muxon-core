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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.edge.DataplaneRenderer.DataplaneCommand;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Overlapping tenant CIDRs are placed in different VRFs and routing tables. */
class DataplaneRendererTest {

  @Test
  void overlappingCidrsUseDistinctTablesAndVrfs() {
    EdgeDesiredState left =
        state(
            vpc("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
            subnet("11111111-1111-1111-1111-111111111111"));
    EdgeDesiredState right =
        state(
            vpc("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"),
            subnet("22222222-2222-2222-2222-222222222222"));
    List<DataplaneCommand> leftCommands = DataplaneRenderer.render(left);
    List<DataplaneCommand> rightCommands = DataplaneRenderer.render(right);
    String leftText = text(leftCommands);
    String rightText = text(rightCommands);
    assertNotEquals(EdgeNames.tableId(left.vpcId()), EdgeNames.tableId(right.vpcId()));
    assertTrue(leftText.contains(EdgeNames.vrf(left.vpcId())));
    assertTrue(rightText.contains(EdgeNames.vrf(right.vpcId())));
    assertFalse(leftText.contains(EdgeNames.iface(right.subnets().get(0).subnetId())));
    assertFalse(rightText.contains(EdgeNames.iface(left.subnets().get(0).subnetId())));
    assertFalse(leftText.contains("route flush"));
    assertFalse(leftText.contains("flush ruleset"));
  }

  @Test
  void crossVpcForwardingIsDroppedInsideTheMuxonTableOnly() {
    EdgeDesiredState left =
        state(
            vpc("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
            subnet("11111111-1111-1111-1111-111111111111"));
    EdgeDesiredState right =
        state(
            vpc("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"),
            subnet("22222222-2222-2222-2222-222222222222"));
    String script = NftablesRenderer.render(List.of(left, right));
    NftablesRenderer.requireMuxonScoped(script);
    String leftIface = EdgeNames.iface(left.subnets().get(0).subnetId());
    String rightIface = EdgeNames.iface(right.subnets().get(0).subnetId());
    assertTrue(
        script.contains(
            "oifname { \"" + leftIface + "\" } ct mark != " + EdgeNames.tableId(left.vpcId())));
    assertTrue(
        script.contains(
            "oifname { \"" + rightIface + "\" } ct mark != " + EdgeNames.tableId(right.vpcId())));
    assertFalse(script.contains("flush ruleset"));
    assertEquals(script, NftablesRenderer.render(List.of(left, right)));
  }

  private static String text(List<DataplaneCommand> commands) {
    StringBuilder builder = new StringBuilder();
    for (DataplaneCommand command : commands) {
      builder.append(String.join(" ", command.argv())).append('\n');
    }
    return builder.toString();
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

  private static UUID vpc(String id) {
    return UUID.fromString(id);
  }

  private static UUID subnet(String id) {
    return UUID.fromString(id);
  }
}
