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
package com.yorel.muxon.services;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.edge.EdgeAgentConnector;
import com.yorel.muxon.providers.network.EdgeNetworkProvider;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class VpnTunnelStatusJobTest {

  private final VpnTunnelRepository tunnels = mock(VpnTunnelRepository.class);
  private final EdgeAgentConnector connector = mock(EdgeAgentConnector.class);
  private final VpnTunnelStatusJob job = new VpnTunnelStatusJob(tunnels, connector);

  @Test
  void anEdgeNodeThatDoesNotAnswerDoesNotHideTheOthers() {
    NetworkEdgeNodeEntity broken = node();
    NetworkEdgeNodeEntity working = node();
    when(tunnels.findServingEdgeNodes()).thenReturn(List.of(broken, working));
    UUID up = UUID.randomUUID();
    UUID down = UUID.randomUUID();
    answer(broken, CompletableFuture.failedFuture(new IllegalStateException("unreachable")));
    answer(
        working,
        CompletableFuture.completedFuture(
            List.of(new EdgeTunnelState(up, true), new EdgeTunnelState(down, false))));

    job.refresh();

    verify(tunnels).markConnectionUnknown(broken.getId());
    verify(tunnels).updateConnection(eq(working.getId()), eq(List.of(up)), eq("UP"), any());
    verify(tunnels).updateConnection(eq(working.getId()), eq(List.of(down)), eq("DOWN"), any());
    verify(tunnels).findServingEdgeNodes();
    verifyNoMoreInteractions(tunnels);
  }

  private void answer(
      NetworkEdgeNodeEntity node, CompletableFuture<List<EdgeTunnelState>> tunnelStates) {
    EdgeNetworkProvider agent = mock(EdgeNetworkProvider.class);
    when(agent.observeTunnels()).thenReturn(tunnelStates);
    when(connector.provider(eq(node.getId()), any())).thenReturn(agent);
  }

  private static NetworkEdgeNodeEntity node() {
    NetworkEdgeNodeEntity node = new NetworkEdgeNodeEntity();
    node.setId(UUID.randomUUID());
    node.setCapabilities("{}");
    return node;
  }
}
