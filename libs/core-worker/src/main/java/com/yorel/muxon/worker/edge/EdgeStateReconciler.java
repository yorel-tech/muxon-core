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
import com.yorel.muxon.edge.EdgeAgentConnector;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredStateBuilder;
import com.yorel.muxon.providers.network.EdgeNetworkProvider;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.SubnetNic;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.worker.edge.EdgeTenantNics.Nic;
import com.yorel.muxon.worker.edge.EdgeVpcLoader.Demand;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Makes the edge nodes match what is saved for one VPC.
 *
 * <p>For each datacenter it reads the VPC, attaches the tenant NICs, and sends the complete state
 * to the edge agent. Nothing is sent when the agent already has the same content. The caller runs
 * it in a transaction; the {@code edge_vpc_state} row lock keeps two workers from sending different
 * generations for the same VPC.
 */
@Component
public class EdgeStateReconciler {

  private static final Logger logger = LoggerFactory.getLogger(EdgeStateReconciler.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Opens a connection to the agent of an edge node. */
  interface Agents {
    EdgeNetworkProvider agent(UUID edgeNodeId, EdgeNodeCapabilities capabilities);
  }

  private final EdgeVpcLoader loader;
  private final SubnetRepository subnets;
  private final NetworkEdgeNodeRepository edgeNodes;
  private final EdgeVpcStateRepository states;
  private final InternetGatewayRepository internetGateways;
  private final NatGatewayRepository natGateways;
  private final LoadBalancerRepository loadBalancers;
  private final LoadBalancerTargetRepository targets;
  private final VpnTunnelRepository vpnTunnels;
  private final EdgeTenantNics nics;
  private final Agents agents;

  @Autowired
  public EdgeStateReconciler(
      EdgeVpcLoader loader,
      SubnetRepository subnets,
      NetworkEdgeNodeRepository edgeNodes,
      EdgeVpcStateRepository states,
      InternetGatewayRepository internetGateways,
      NatGatewayRepository natGateways,
      LoadBalancerRepository loadBalancers,
      LoadBalancerTargetRepository targets,
      VpnTunnelRepository vpnTunnels,
      EdgeTenantNics nics,
      EdgeAgentConnector connector) {
    this(
        loader,
        subnets,
        edgeNodes,
        states,
        internetGateways,
        natGateways,
        loadBalancers,
        targets,
        vpnTunnels,
        nics,
        (Agents) connector::provider);
  }

  EdgeStateReconciler(
      EdgeVpcLoader loader,
      SubnetRepository subnets,
      NetworkEdgeNodeRepository edgeNodes,
      EdgeVpcStateRepository states,
      InternetGatewayRepository internetGateways,
      NatGatewayRepository natGateways,
      LoadBalancerRepository loadBalancers,
      LoadBalancerTargetRepository targets,
      VpnTunnelRepository vpnTunnels,
      EdgeTenantNics nics,
      Agents agents) {
    this.loader = loader;
    this.subnets = subnets;
    this.edgeNodes = edgeNodes;
    this.states = states;
    this.internetGateways = internetGateways;
    this.natGateways = natGateways;
    this.loadBalancers = loadBalancers;
    this.targets = targets;
    this.vpnTunnels = vpnTunnels;
    this.nics = nics;
    this.agents = agents;
  }

  /** Returns true if an edge node was changed. */
  public boolean reconcile(UUID vpcId) {
    boolean changed = false;
    List<UUID> served = new ArrayList<>();
    List<UUID> appliedTunnels = new ArrayList<>();
    UUID internetGateway = null;
    NetworkEdgeNodeEntity internetNode = null;
    for (UUID datacenterId : subnets.findDatacenterIdsByVpcId(vpcId)) {
      NetworkEdgeNodeEntity node =
          edgeNodes
              .findFirstByDatacenterIdAndStatus(datacenterId, NetworkEdgeNodeStatus.ACTIVE)
              .orElse(null);
      if (node == null) {
        if (loader.load(vpcId, datacenterId).needsEdge()) {
          throw new NoEdgeNodeException(datacenterId);
        }
        continue;
      }
      states.createIfAbsent(vpcId, node.getId());
      EdgeVpcStateEntity row = states.findForUpdate(vpcId, node.getId()).orElseThrow();
      // Read after taking the lock, so this run sees every change that is already committed.
      Demand demand = loader.load(vpcId, datacenterId);
      served.add(node.getId());
      if (!demand.needsEdge()) {
        demand.notReady().forEach(id -> loadBalancers.updateStatus(id, "PENDING"));
        demand.targetHealth().forEach(targets::updateStatus);
        changed |= clear(row, node);
        continue;
      }
      changed |= apply(row, node, demand);
      demand.vpnTunnels().forEach(tunnel -> appliedTunnels.add(tunnel.tunnelId()));
      if (demand.internetGateway().isPresent()) {
        internetGateway = demand.internetGateway().get();
        internetNode = internetNode == null ? node : internetNode;
      }
    }
    if (internetGateway != null) {
      internetGateways.markApplied(internetGateway, "ACTIVE", internetNode);
    }
    for (VpnTunnelEntity tunnel : vpnTunnels.findByVpcId(vpcId)) {
      if (!appliedTunnels.contains(tunnel.getId())) {
        vpnTunnels.markNotApplied(tunnel.getId());
      }
    }
    for (EdgeVpcStateEntity stale : states.findByVpcId(vpcId)) {
      if (!served.contains(stale.getEdgeNodeId())) {
        changed |= clearStale(vpcId, stale.getEdgeNodeId());
      }
    }
    return changed;
  }

  /** Called when reconciliation gave up. Resources that already work stay active. */
  public void markFailed(UUID vpcId) {
    internetGateways.markPendingFailed(vpcId);
    natGateways.markPendingFailed(vpcId);
    loadBalancers.markPendingFailed(vpcId);
    vpnTunnels.markPendingFailed(vpcId);
  }

  private boolean apply(EdgeVpcStateEntity row, NetworkEdgeNodeEntity node, Demand demand) {
    EdgeNodeCapabilities capabilities = EdgeNodeCapabilities.parse(node.getCapabilities());
    List<Nic> known = readNics(row);
    List<UUID> wanted = demand.subnets().stream().map(SubnetEntity::getId).toList();
    List<SubnetNic> attachments = new ArrayList<>();
    for (SubnetEntity subnet : demand.subnets()) {
      Nic nic = nics.attach(subnet, capabilities);
      if (nic != null) {
        known.removeIf(old -> old.subnetId().equals(subnet.getId()));
        known.add(nic);
        writeNics(row, known);
      }
      attachments.add(
          new SubnetNic(
              subnet.getId(),
              subnet.getCidr(),
              EdgeVpcLoader.gatewayIp(subnet),
              nic == null ? null : nic.attachment()));
    }
    EdgeDesiredState desired =
        EdgeDesiredStateBuilder.build(
            new EdgeVpcSnapshot(
                row.getVpcId(),
                node.getId(),
                1,
                capabilities.advertisementMode(),
                capabilities.upstreamNextHop(),
                capabilities.upstreamOnLinkCidr(),
                attachments,
                demand.routes(),
                demand.natGateways(),
                demand.floatingIps(),
                List.of(),
                demand.loadBalancers(),
                demand.vpnTunnels()));
    boolean changed = send(row, node, capabilities, desired);

    demand
        .natGateways()
        .forEach(nat -> natGateways.markApplied(nat.natGatewayId(), "ACTIVE", node));
    demand.loadBalancers().forEach(lb -> loadBalancers.updateStatus(lb.loadBalancerId(), "ACTIVE"));
    demand.vpnTunnels().forEach(tunnel -> vpnTunnels.markApplied(tunnel.tunnelId(), node));
    demand.notReady().forEach(id -> loadBalancers.updateStatus(id, "PENDING"));
    demand.targetHealth().forEach(targets::updateStatus);
    detachExcept(row, wanted);
    return changed;
  }

  /** Removes the VPC from an edge node: first its rules, then its NICs, then the record of it. */
  private boolean clear(EdgeVpcStateEntity row, NetworkEdgeNodeEntity node) {
    boolean changed = false;
    if (row.getGeneration() > 0 || !readNics(row).isEmpty()) {
      EdgeNodeCapabilities capabilities = EdgeNodeCapabilities.parse(node.getCapabilities());
      EdgeDesiredState empty =
          EdgeDesiredStateBuilder.build(
              new EdgeVpcSnapshot(
                  row.getVpcId(),
                  node.getId(),
                  1,
                  capabilities.advertisementMode(),
                  capabilities.upstreamNextHop(),
                  List.of(),
                  List.of(),
                  List.of(),
                  List.of(),
                  List.of(),
                  List.of()));
      changed = send(row, node, capabilities, empty);
      detachExcept(row, List.of());
    }
    states.delete(row);
    return changed;
  }

  /**
   * Clears a node that no longer serves the VPC. A node that was taken out of service may be gone,
   * so a failure there must not stop the VPC from working elsewhere.
   */
  private boolean clearStale(UUID vpcId, UUID edgeNodeId) {
    EdgeVpcStateEntity row = states.findForUpdate(vpcId, edgeNodeId).orElse(null);
    NetworkEdgeNodeEntity node = edgeNodes.findById(edgeNodeId).orElse(null);
    if (row == null || node == null) {
      return false;
    }
    try {
      return clear(row, node);
    } catch (RuntimeException e) {
      if (node.getStatus() == NetworkEdgeNodeStatus.ACTIVE) {
        throw e;
      }
      logger.warn(
          "Could not remove VPC {} from inactive edge node {}: {}",
          vpcId,
          edgeNodeId,
          e.getMessage());
      return false;
    }
  }

  private boolean send(
      EdgeVpcStateEntity row,
      NetworkEdgeNodeEntity node,
      EdgeNodeCapabilities capabilities,
      EdgeDesiredState desired) {
    EdgeNetworkProvider agent = agents.agent(node.getId(), capabilities);
    String digest = EdgeDesiredStateBuilder.contentDigest(desired);
    long observed = await(agent.observeGeneration(row.getVpcId()));
    // A replaced edge machine reports generation 0 and gets the state again.
    if (digest.equals(row.getContentDigest()) && observed == row.getGeneration()) {
      return false;
    }
    long generation = Math.max(observed, row.getGeneration()) + 1;
    await(agent.applyDesiredState(desired.withGeneration(generation)));
    row.setGeneration(generation);
    row.setContentDigest(digest);
    states.save(row);
    logger.info(
        "Edge node {} now has generation {} of VPC {}", node.getId(), generation, row.getVpcId());
    return true;
  }

  private void detachExcept(EdgeVpcStateEntity row, List<UUID> wanted) {
    List<Nic> known = readNics(row);
    for (Nic nic : List.copyOf(known)) {
      if (!wanted.contains(nic.subnetId())) {
        nics.detach(nic);
        known.remove(nic);
        writeNics(row, known);
      }
    }
  }

  private static List<Nic> readNics(EdgeVpcStateEntity row) {
    return row.getAttachments() == null
        ? new ArrayList<>()
        : new ArrayList<>(
            MAPPER.readValue(row.getAttachments(), new TypeReference<List<Nic>>() {}));
  }

  private void writeNics(EdgeVpcStateEntity row, List<Nic> known) {
    row.setAttachments(MAPPER.writeValueAsString(known));
    states.save(row);
  }

  private static <T> T await(java.util.concurrent.CompletableFuture<T> call) {
    try {
      return call.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new NetworkProviderException(
          ProviderErrorCategory.TIMEOUT_UNKNOWN, "interrupted while waiting for the edge agent");
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException cause) {
        throw cause;
      }
      throw new NetworkProviderException(
          ProviderErrorCategory.UNAVAILABLE, "edge agent call failed: " + e.getCause());
    }
  }

  /** The datacenter has no active edge node yet, so the resources keep waiting. */
  public static final class NoEdgeNodeException extends NetworkProviderException {

    NoEdgeNodeException(UUID datacenterId) {
      super(
          ProviderErrorCategory.INVALID_CONFIGURATION,
          "datacenter " + datacenterId + " has no active edge node");
    }
  }
}
