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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.AddressService;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.FloatingAssociation;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.NatGateway;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.SubnetNic;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EdgeDesiredStateBuilderTest {

  private static final UUID VPC = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID EDGE = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID SUBNET = UUID.fromString("33333333-3333-3333-3333-333333333333");

  @Test
  void identicalInputIsByteStable() {
    EdgeDesiredState first = EdgeDesiredStateBuilder.build(snapshot("ON_LINK", null));
    EdgeDesiredState second = EdgeDesiredStateBuilder.build(snapshot("ON_LINK", null));
    assertEquals(first, second);
    assertEquals(first.digest(), second.digest());
    assertEquals("ON_LINK", uplink(first).targetRef());
    assertTrue(first.routes().stream().anyMatch(route -> "LOCAL".equals(route.targetType())));
    assertTrue(first.dhcpSubnets().stream().noneMatch(dhcp -> dhcp.cidr().equals("10.0.2.0/24")));
    assertEquals(1, first.dhcpSubnets().size());
  }

  @Test
  void duplicateDeliveryKeepsOneGeneration() {
    EdgeGenerationLedger ledger = new EdgeGenerationLedger();
    EdgeDesiredState first =
        ledger.accept(EdgeDesiredStateBuilder.build(snapshot("ON_LINK", null)));
    EdgeDesiredState second =
        ledger.accept(EdgeDesiredStateBuilder.build(snapshot("ON_LINK", null)));
    assertEquals(first.generation(), second.generation());
    assertEquals(first.digest(), second.digest());
    EdgeVpcSnapshot changed = snapshot("STATIC_ROUTE", "192.168.1.1");
    EdgeDesiredState third = ledger.accept(EdgeDesiredStateBuilder.build(changed));
    assertEquals(first.generation() + 1, third.generation());
    assertEquals("STATIC_ROUTE:192.168.1.1", uplink(third).targetRef());
  }

  @Test
  void theNetworkOfTheUplinkIsReachedDirectly() {
    RouteEntry internet = new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw");
    assertEquals(List.of("192.168.0.0/24"), onLink("ON_LINK", "192.168.0.7/24", internet));
    assertEquals(List.of(), onLink("ON_LINK", null, internet));
    assertEquals(List.of(), onLink("STATIC_ROUTE", "192.168.0.0/24", internet));
    // A VPC that does not use the uplink has no way to that network.
    assertEquals(List.of(), onLink("ON_LINK", "192.168.0.0/24"));
    // The subnets and routes of the VPC win.
    assertEquals(List.of(), onLink("ON_LINK", "10.0.0.0/16", internet));
    assertEquals(
        List.of(),
        onLink(
            "ON_LINK",
            "192.168.0.0/24",
            internet,
            new RouteEntry("192.168.0.0/24", "INSTANCE", "10.0.1.8")));
  }

  private static List<String> onLink(String mode, String network, RouteEntry... routes) {
    return EdgeDesiredStateBuilder.build(
            new EdgeVpcSnapshot(
                VPC,
                EDGE,
                1,
                mode,
                "192.168.0.1",
                network,
                List.of(new SubnetNic(SUBNET, "10.0.1.0/24", "10.0.1.1", null)),
                List.of(routes),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()))
        .routes()
        .stream()
        .filter(route -> "ON_LINK".equals(route.targetType()))
        .map(EdgeDesiredState.EdgeRoute::destinationCidr)
        .toList();
  }

  @Test
  void rejectsPeeringAndUnknownAdvertisement() {
    EdgeVpcSnapshot peering =
        new EdgeVpcSnapshot(
            VPC,
            EDGE,
            1,
            "ON_LINK",
            null,
            List.of(new SubnetNic(SUBNET, "10.0.1.0/24", "10.0.1.1", null)),
            List.of(new RouteEntry("10.8.0.0/16", "VPC_PEERING", "peer-1")),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    assertThrows(IllegalArgumentException.class, () -> EdgeDesiredStateBuilder.build(peering));
    assertThrows(
        IllegalArgumentException.class, () -> EdgeDesiredStateBuilder.build(snapshot("BGP", null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> EdgeDesiredStateBuilder.build(snapshot("STATIC_ROUTE", null)));
  }

  @Test
  void oneAddressOwnerPerSubnet() {
    AddressService edge =
        new AddressService(SUBNET, "EDGE_DHCP", "10.0.1.0/24", "10.0.1.10", "10.0.1.20", List.of());
    AddressService external =
        new AddressService(SUBNET, "EXTERNAL", "10.0.1.0/24", null, null, List.of());
    EdgeVpcSnapshot both =
        new EdgeVpcSnapshot(
            VPC,
            EDGE,
            1,
            "ON_LINK",
            null,
            List.of(new SubnetNic(SUBNET, "10.0.1.0/24", "10.0.1.1", null)),
            List.of(),
            List.of(),
            List.of(),
            List.of(edge, external),
            List.of());
    assertThrows(IllegalArgumentException.class, () -> EdgeDesiredStateBuilder.build(both));
  }

  @Test
  void reconcileQueueCoalescesOneVpc() {
    EdgeReconcileQueue queue = new EdgeReconcileQueue();
    assertTrue(queue.offer(VPC));
    assertFalse(queue.offer(VPC));
    queue.complete(VPC);
    assertTrue(queue.offer(VPC));
    var command = EdgeReconcileQueue.command(VPC);
    assertEquals(NetworkQueueCommands.EDGE_STATE_RECONCILE, command.queueType());
    assertEquals(EntityType.VPC, command.entityType());
    assertEquals(VPC, command.entityId());
  }

  private static EdgeDesiredState.EdgeRoute uplink(EdgeDesiredState state) {
    return state.routes().stream()
        .filter(route -> "INTERNET_GATEWAY".equals(route.targetType()))
        .findFirst()
        .orElseThrow();
  }

  private static EdgeVpcSnapshot snapshot(String mode, String hop) {
    UUID other = UUID.fromString("44444444-4444-4444-4444-444444444444");
    return new EdgeVpcSnapshot(
        VPC,
        EDGE,
        3,
        mode,
        hop,
        List.of(
            new SubnetNic(SUBNET, "10.0.1.0/24", "10.0.1.1", null),
            new SubnetNic(other, "10.0.2.0/24", "10.0.2.1", null)),
        List.of(
            new RouteEntry("0.0.0.0/0", "INTERNET_GATEWAY", "igw"),
            new RouteEntry("192.0.2.0/24", "INSTANCE", "10.0.1.8")),
        List.of(
            new NatGateway(
                UUID.fromString("55555555-5555-5555-5555-555555555555"),
                SUBNET,
                "203.0.113.10",
                List.of("10.0.2.0/24"))),
        List.of(
            new FloatingAssociation(
                UUID.fromString("66666666-6666-6666-6666-666666666666"),
                "203.0.113.20",
                "10.0.1.5",
                UUID.fromString("77777777-7777-7777-7777-777777777777"))),
        List.of(
            new AddressService(
                SUBNET, "EDGE_DHCP", "10.0.1.0/24", "10.0.1.10", "10.0.1.50", List.of("10.0.1.1")),
            new AddressService(other, "PROXMOX_DHCP", "10.0.2.0/24", null, null, List.of())),
        List.of());
  }
}
