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
package com.yorel.muxon.worker.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.EdgeVpcStateEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity.NetworkEdgeNodeStatus;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import com.yorel.muxon.db.repository.EdgeVpcStateRepository;
import com.yorel.muxon.db.repository.InternetGatewayRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.LoadBalancerTargetRepository;
import com.yorel.muxon.db.repository.NatGatewayRepository;
import com.yorel.muxon.db.repository.NetworkEdgeNodeRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeApplyResult;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import com.yorel.muxon.providers.network.EdgeNetworkProvider;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.worker.edge.EdgeTenantNics.Nic;
import com.yorel.muxon.worker.edge.EdgeVpcLoader.Demand;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EdgeStateReconcilerTest {

  private final UUID vpcId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID gatewayId = UUID.randomUUID();
  private final EdgeVpcLoader loader = mock(EdgeVpcLoader.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final NetworkEdgeNodeRepository nodes = mock(NetworkEdgeNodeRepository.class);
  private final EdgeVpcStateRepository states = mock(EdgeVpcStateRepository.class);
  private final InternetGatewayRepository gateways = mock(InternetGatewayRepository.class);
  private final NatGatewayRepository nats = mock(NatGatewayRepository.class);
  private final LoadBalancerRepository balancers = mock(LoadBalancerRepository.class);
  private final LoadBalancerTargetRepository targets = mock(LoadBalancerTargetRepository.class);
  private final VpnTunnelRepository tunnels = mock(VpnTunnelRepository.class);
  private final EdgeTenantNics nics = mock(EdgeTenantNics.class);
  private final FakeAgent agent = new FakeAgent();
  private final EdgeStateReconciler reconciler =
      new EdgeStateReconciler(
          loader,
          subnets,
          nodes,
          states,
          gateways,
          nats,
          balancers,
          targets,
          tunnels,
          nics,
          (id, capabilities) -> agent);

  private final NetworkEdgeNodeEntity node = new NetworkEdgeNodeEntity();
  private EdgeVpcStateEntity row;
  private final SubnetEntity subnet = new SubnetEntity();

  @BeforeEach
  void setUp() {
    node.setId(UUID.randomUUID());
    node.setStatus(NetworkEdgeNodeStatus.ACTIVE);
    node.setCapabilities("{\"upstreamNextHop\":\"203.0.113.1\"}");
    row = new EdgeVpcStateEntity(vpcId, node.getId());
    subnet.setId(UUID.randomUUID());
    subnet.setCidr("10.0.1.0/24");
    when(subnets.findDatacenterIdsByVpcId(vpcId)).thenReturn(List.of(datacenterId));
    when(nodes.findFirstByDatacenterIdAndStatus(datacenterId, NetworkEdgeNodeStatus.ACTIVE))
        .thenReturn(Optional.of(node));
    when(nodes.findById(node.getId())).thenReturn(Optional.of(node));
    when(states.findForUpdate(vpcId, node.getId())).thenReturn(Optional.of(row));
    when(states.findByVpcId(vpcId)).thenReturn(List.of(row));
    when(nics.attach(any(), any())).thenReturn(nic(subnet.getId()));
    demand(List.of(subnet), Optional.of(gatewayId));
  }

  @Test
  void aSavedGatewayIsSentAndThenActive() {
    assertTrue(reconciler.reconcile(vpcId));

    EdgeDesiredState sent = agent.sent.get(0);
    assertEquals(1, sent.generation());
    assertEquals("mac=BC:24:11:00:00:02", sent.subnets().get(0).providerAttachment());
    assertEquals("10.0.1.1", sent.subnets().get(0).gatewayIp());
    assertEquals("203.0.113.1", sent.uplink().nextHop());
    verify(gateways).markApplied(gatewayId, "ACTIVE", node);
    assertEquals(1, row.getGeneration());
  }

  @Test
  void theNetworkOfTheUplinkIsSentWhenTheNodeNamesIt() {
    node.setCapabilities(
        "{\"upstreamNextHop\":\"203.0.113.1\",\"upstreamOnLinkCidr\":\"203.0.113.0/24\"}");
    demand(
        List.of(subnet),
        List.of(new RouteEntry("0.0.0.0/0", "NAT_GATEWAY", gatewayId.toString())),
        Optional.of(gatewayId));
    reconciler.reconcile(vpcId);
    assertTrue(
        agent.sent.get(0).routes().stream()
            .anyMatch(
                route ->
                    "ON_LINK".equals(route.targetType())
                        && "203.0.113.0/24".equals(route.destinationCidr())));
  }

  @Test
  void unchangedContentIsNotSentAgainButAReplacedMachineGetsIt() {
    reconciler.reconcile(vpcId);
    assertFalse(reconciler.reconcile(vpcId));
    assertEquals(1, agent.sent.size());

    agent.generation = 0;
    assertTrue(reconciler.reconcile(vpcId));
    assertEquals(2, agent.sent.get(1).generation());
  }

  @Test
  void aRefusedStateChangesNoStatusAndRemembersTheNic() {
    agent.failure =
        new NetworkProviderException(ProviderErrorCategory.PROVIDER_TASK_FAILED, "refused");
    assertThrows(NetworkProviderException.class, () -> reconciler.reconcile(vpcId));
    verify(gateways, never()).markApplied(any(), any(), any());
    assertEquals(0, row.getGeneration());
    assertTrue(row.getAttachments().contains(subnet.getId().toString()));
  }

  @Test
  void rulesAreRemovedBeforeTheNicWhenNothingIsLeft() {
    reconciler.reconcile(vpcId);
    demand(List.of(subnet), Optional.empty());

    assertTrue(reconciler.reconcile(vpcId));

    assertEquals(List.of(), agent.sent.get(1).subnets());
    var order = inOrder(nics, states);
    order.verify(nics).detach(eq(nic(subnet.getId())));
    order.verify(states).delete(row);
  }

  @Test
  void aDeletedVpcIsRemovedFromTheNodeThatServedIt() {
    reconciler.reconcile(vpcId);
    when(subnets.findDatacenterIdsByVpcId(vpcId)).thenReturn(List.of());
    assertTrue(reconciler.reconcile(vpcId));
    assertEquals(List.of(), agent.sent.get(1).subnets());
    verify(states).delete(row);
  }

  @Test
  void withoutAnEdgeNodeTheResourcesWait() {
    when(nodes.findFirstByDatacenterIdAndStatus(datacenterId, NetworkEdgeNodeStatus.ACTIVE))
        .thenReturn(Optional.empty());
    assertThrows(EdgeStateReconciler.NoEdgeNodeException.class, () -> reconciler.reconcile(vpcId));
    assertTrue(agent.sent.isEmpty());
  }

  @Test
  void aVpnTunnelIsActiveOnceTheEdgeNodeHasItAndPendingAfterItsSubnetIsGone() {
    UUID tunnelId = UUID.randomUUID();
    VpnTunnelEntity saved = new VpnTunnelEntity();
    saved.setId(tunnelId);
    when(tunnels.findByVpcId(vpcId)).thenReturn(List.of(saved));
    demand(List.of(subnet), Optional.empty(), tunnel(tunnelId, 1));

    assertTrue(reconciler.reconcile(vpcId));

    assertEquals(tunnelId, agent.sent.get(0).vpnTunnels().get(0).tunnelId());
    verify(tunnels).markApplied(tunnelId, node);
    verify(tunnels, never()).markNotApplied(any());

    demand(List.of(), Optional.empty(), tunnel(tunnelId, 1));
    reconciler.reconcile(vpcId);
    assertEquals(List.of(), agent.sent.get(1).vpnTunnels());
    verify(tunnels).markNotApplied(tunnelId);
  }

  @Test
  void aNewPreSharedKeyIsSent() {
    UUID tunnelId = UUID.randomUUID();
    demand(List.of(subnet), Optional.empty(), tunnel(tunnelId, 1));
    reconciler.reconcile(vpcId);
    demand(List.of(subnet), Optional.empty(), tunnel(tunnelId, 2));
    assertTrue(reconciler.reconcile(vpcId));
    assertEquals(2, agent.sent.get(1).vpnTunnels().get(0).pskVersion());
  }

  @Test
  void aTunnelThatNeverWorkedIsMarkedFailed() {
    reconciler.markFailed(vpcId);
    verify(tunnels).markPendingFailed(vpcId);
  }

  private static EdgeVpnTunnel tunnel(UUID id, int keyVersion) {
    return new EdgeVpnTunnel(
        id,
        "203.0.113.11",
        "198.51.100.2",
        "198.51.100.2",
        List.of("10.0.0.0/16"),
        List.of("192.168.1.0/24"),
        keyVersion,
        "a-key-with-twenty-characters");
  }

  private void demand(
      List<SubnetEntity> active, Optional<UUID> gateway, EdgeVpnTunnel... vpnTunnels) {
    demand(active, List.of(), gateway, vpnTunnels);
  }

  private void demand(
      List<SubnetEntity> active,
      List<RouteEntry> routes,
      Optional<UUID> gateway,
      EdgeVpnTunnel... vpnTunnels) {
    when(loader.load(vpcId, datacenterId))
        .thenReturn(
            new Demand(
                active,
                routes,
                gateway,
                List.of(),
                List.of(),
                List.of(),
                List.of(vpnTunnels),
                List.of(),
                Map.of()));
  }

  private static final UUID PROVIDER = UUID.randomUUID();

  private static Nic nic(UUID subnetId) {
    return new Nic(subnetId, PROVIDER, "pve1", "900", "vn1", null, false, "BC:24:11:00:00:02");
  }

  private static final class FakeAgent implements EdgeNetworkProvider {
    private final List<EdgeDesiredState> sent = new ArrayList<>();
    private long generation;
    private RuntimeException failure;

    @Override
    public String id() {
      return "fake";
    }

    @Override
    public UUID edgeNodeId() {
      return null;
    }

    @Override
    public CompletableFuture<EdgeApplyResult> applyDesiredState(EdgeDesiredState desired) {
      if (failure != null) {
        return CompletableFuture.failedFuture(failure);
      }
      sent.add(desired);
      generation = desired.generation();
      return CompletableFuture.completedFuture(
          new EdgeApplyResult(desired.vpcId(), desired.edgeNodeId(), generation, true, "applied"));
    }

    @Override
    public CompletableFuture<Long> observeGeneration(UUID vpcId) {
      return CompletableFuture.completedFuture(generation);
    }

    @Override
    public CompletableFuture<EdgeApplyResult> rollbackToPrevious(UUID vpcId) {
      throw new UnsupportedOperationException();
    }
  }
}
