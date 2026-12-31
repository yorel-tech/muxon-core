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

import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.edge.EdgeAgentConnector;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Asks the edge nodes which VPN tunnels are connected, and saves the answers. */
@Component
public class VpnTunnelStatusJob {

  private static final Logger logger = LoggerFactory.getLogger(VpnTunnelStatusJob.class);

  private final VpnTunnelRepository tunnels;
  private final EdgeAgentConnector connector;

  public VpnTunnelStatusJob(VpnTunnelRepository tunnels, EdgeAgentConnector connector) {
    this.tunnels = tunnels;
    this.connector = connector;
  }

  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.edge.vpn-status-interval-ms:30000}",
      fixedDelayString = "${muxon.edge.vpn-status-interval-ms:30000}")
  public void refresh() {
    for (NetworkEdgeNodeEntity node : tunnels.findServingEdgeNodes()) {
      try {
        save(node.getId(), observe(node));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException | RuntimeException e) {
        Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
        logger.warn(
            "Edge node {} did not report its VPN tunnels: {}", node.getId(), cause.getMessage());
        tunnels.markConnectionUnknown(node.getId());
      }
    }
  }

  private List<EdgeTunnelState> observe(NetworkEdgeNodeEntity node)
      throws ExecutionException, InterruptedException {
    return connector
        .provider(node.getId(), EdgeNodeCapabilities.parse(node.getCapabilities()))
        .observeTunnels()
        .get();
  }

  private void save(UUID nodeId, List<EdgeTunnelState> states) {
    Instant now = Instant.now();
    for (boolean up : new boolean[] {true, false}) {
      List<UUID> ids =
          states.stream().filter(state -> state.up() == up).map(EdgeTunnelState::tunnelId).toList();
      if (!ids.isEmpty()) {
        tunnels.updateConnection(nodeId, ids, up ? "UP" : "DOWN", now);
      }
    }
  }
}
