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

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.InternetGatewayEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity;
import com.yorel.muxon.db.model.LoadBalancerListenerEntity;
import com.yorel.muxon.db.model.LoadBalancerTargetEntity;
import com.yorel.muxon.db.model.NatGatewayEntity;
import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.InternetGatewayRepository;
import com.yorel.muxon.db.repository.LoadBalancerListenerRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.LoadBalancerTargetRepository;
import com.yorel.muxon.db.repository.NatGatewayRepository;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import com.yorel.muxon.providers.network.EdgeLoadBalancerReadiness;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.FloatingAssociation;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.NatGateway;
import com.yorel.muxon.providers.network.EdgeVpcSnapshot.RouteEntry;
import com.yorel.muxon.providers.network.Ipv4;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reads what the edge node of one datacenter has to do for one VPC. */
@Component
public class EdgeVpcLoader {

  /** Upper limit of listeners on one load balancer. */
  static final int MAX_LISTENERS = 128;

  /** The parts of the desired state that come from the database, before NICs are attached. */
  public record Demand(
      List<SubnetEntity> subnets,
      List<RouteEntry> routes,
      Optional<UUID> internetGateway,
      List<NatGateway> natGateways,
      List<FloatingAssociation> floatingIps,
      List<EdgeLoadBalancer> loadBalancers,
      List<EdgeVpnTunnel> vpnTunnels,
      List<UUID> notReady,
      Map<UUID, String> targetHealth) {

    /** True when the VPC uses something that only an edge node can provide. */
    boolean needsEdge() {
      return !subnets.isEmpty()
          && (internetGateway.isPresent()
              || !natGateways.isEmpty()
              || !floatingIps.isEmpty()
              || !loadBalancers.isEmpty()
              || !vpnTunnels.isEmpty());
    }
  }

  private final SubnetRepository subnets;
  private final RouteTableRepository routeTables;
  private final RouteTableEntryRepository routeEntries;
  private final InternetGatewayRepository internetGateways;
  private final NatGatewayRepository natGateways;
  private final FloatingIpRepository floatingIps;
  private final LoadBalancerRepository loadBalancers;
  private final LoadBalancerListenerRepository listeners;
  private final LoadBalancerTargetRepository targets;
  private final VpnTunnelRepository vpnTunnels;
  private final VmRepository vms;

  public EdgeVpcLoader(
      SubnetRepository subnets,
      RouteTableRepository routeTables,
      RouteTableEntryRepository routeEntries,
      InternetGatewayRepository internetGateways,
      NatGatewayRepository natGateways,
      FloatingIpRepository floatingIps,
      LoadBalancerRepository loadBalancers,
      LoadBalancerListenerRepository listeners,
      LoadBalancerTargetRepository targets,
      VpnTunnelRepository vpnTunnels,
      VmRepository vms) {
    this.subnets = subnets;
    this.routeTables = routeTables;
    this.routeEntries = routeEntries;
    this.internetGateways = internetGateways;
    this.natGateways = natGateways;
    this.floatingIps = floatingIps;
    this.loadBalancers = loadBalancers;
    this.listeners = listeners;
    this.targets = targets;
    this.vpnTunnels = vpnTunnels;
    this.vms = vms;
  }

  public Demand load(UUID vpcId, UUID datacenterId) {
    List<SubnetEntity> active =
        subnets.findByVpcIdAndDatacenterId(vpcId, datacenterId).stream()
            .filter(subnet -> subnet.getStatus() == SubnetStatus.ACTIVE)
            .toList();
    Optional<UUID> internetGateway =
        internetGateways.findByVpcId(vpcId).map(InternetGatewayEntity::getId);
    List<NatGatewayEntity> nats =
        natGateways.findByVpcId(vpcId).stream()
            .filter(nat -> inDatacenter(nat.getSubnet(), datacenterId))
            .filter(nat -> nat.getFloatingIp() != null)
            .toList();
    Map<UUID, List<RouteTableEntryEntity>> tables = effectiveTables(vpcId, active);

    List<EdgeLoadBalancer> ready = new ArrayList<>();
    List<UUID> notReady = new ArrayList<>();
    Map<UUID, String> health = new LinkedHashMap<>();
    for (LoadBalancerEntity entity : loadBalancers.findByVpcId(vpcId)) {
      if (!inDatacenter(entity.getSubnet(), datacenterId)) {
        continue;
      }
      EdgeLoadBalancer balancer = loadBalancer(entity, active, health);
      if (EdgeLoadBalancerReadiness.evaluate(balancer, MAX_LISTENERS).active()) {
        ready.add(balancer);
      } else {
        notReady.add(entity.getId());
      }
    }
    return new Demand(
        active,
        routes(active, tables, internetGateway, nats),
        internetGateway,
        nats.stream().map(nat -> natGateway(nat, active, tables)).toList(),
        associations(vpcId, datacenterId, active),
        List.copyOf(ready),
        tunnels(vpcId, datacenterId),
        List.copyOf(notReady),
        health);
  }

  /** The gateway address of a subnet: the configured one, or else its first host. */
  static String gatewayIp(SubnetEntity subnet) {
    String configured = subnet.getGatewayIp();
    return configured == null || configured.isBlank()
        ? Ipv4.toText(Ipv4.network(subnet.getCidr()) + 1)
        : configured;
  }

  /** Route entries per subnet: its own table if it has one, otherwise the main table. */
  private Map<UUID, List<RouteTableEntryEntity>> effectiveTables(
      UUID vpcId, List<SubnetEntity> active) {
    UUID main =
        routeTables.findByVpcIdAndIsMain(vpcId, true).map(RouteTableEntity::getId).orElse(null);
    Map<UUID, List<RouteTableEntryEntity>> byTable = new HashMap<>();
    Map<UUID, List<RouteTableEntryEntity>> bySubnet = new LinkedHashMap<>();
    for (SubnetEntity subnet : active) {
      UUID table = subnet.getRouteTable() == null ? main : subnet.getRouteTable().getId();
      bySubnet.put(
          subnet.getId(),
          table == null
              ? List.of()
              : byTable.computeIfAbsent(table, routeEntries::findByRouteTableId));
    }
    return bySubnet;
  }

  /**
   * Merges the tables, because the edge has one routing table for each VPC. Internet and NAT
   * gateways share the uplink, so the same destination may use both. Any other disagreement between
   * two subnets cannot be expressed and is an error.
   */
  private List<RouteEntry> routes(
      List<SubnetEntity> active,
      Map<UUID, List<RouteTableEntryEntity>> tables,
      Optional<UUID> internetGateway,
      List<NatGatewayEntity> nats) {
    Map<String, RouteEntry> merged = new LinkedHashMap<>();
    for (List<RouteTableEntryEntity> entries : tables.values()) {
      for (RouteTableEntryEntity entry : entries) {
        RouteEntry route = route(entry, active, internetGateway, nats);
        if (route == null) {
          continue;
        }
        RouteEntry known = merged.get(route.destinationCidr());
        if (known == null) {
          merged.put(route.destinationCidr(), route);
        } else if (uplink(known) && uplink(route)) {
          if ("INTERNET_GATEWAY".equals(route.targetType())) {
            merged.put(route.destinationCidr(), route);
          }
        } else if (!known.equals(route)) {
          throw new IllegalArgumentException(
              "route " + route.destinationCidr() + " has different targets in different subnets");
        }
      }
    }
    return List.copyOf(merged.values());
  }

  /** Null for a route that is not for the edge or whose target does not exist (any more). */
  private RouteEntry route(
      RouteTableEntryEntity entry,
      List<SubnetEntity> active,
      Optional<UUID> internetGateway,
      List<NatGatewayEntity> nats) {
    String destination = entry.getDestinationCidr();
    UUID target = entry.getTargetId();
    String type = entry.getTargetType().name();
    return switch (entry.getTargetType()) {
      case LOCAL -> null;
      case INTERNET_GATEWAY ->
          internetGateway.isPresent() && internetGateway.get().equals(target)
              ? new RouteEntry(destination, type, null)
              : null;
      case NAT_GATEWAY ->
          nats.stream().anyMatch(nat -> nat.getId().equals(target))
              ? new RouteEntry(destination, type, target.toString())
              : null;
      case INSTANCE ->
          target == null
              ? null
              : vms.findById(target)
                  .map(vm -> address(vm, active))
                  .map(address -> new RouteEntry(destination, type, address))
                  .orElse(null);
      case VPC_PEERING -> new RouteEntry(destination, type, null);
    };
  }

  private static boolean uplink(RouteEntry route) {
    return "INTERNET_GATEWAY".equals(route.targetType())
        || "NAT_GATEWAY".equals(route.targetType());
  }

  private static NatGateway natGateway(
      NatGatewayEntity nat,
      List<SubnetEntity> active,
      Map<UUID, List<RouteTableEntryEntity>> tables) {
    List<String> sources =
        active.stream()
            .filter(
                subnet ->
                    tables.get(subnet.getId()).stream()
                        .anyMatch(entry -> nat.getId().equals(entry.getTargetId())))
            .map(SubnetEntity::getCidr)
            .toList();
    return new NatGateway(
        nat.getId(), nat.getSubnet().getId(), nat.getFloatingIp().getIpAddress(), sources);
  }

  private List<FloatingAssociation> associations(
      UUID vpcId, UUID datacenterId, List<SubnetEntity> active) {
    List<FloatingAssociation> associations = new ArrayList<>();
    for (FloatingIpEntity floating : floatingIps.findAssociatedInVpc(vpcId, datacenterId)) {
      VmEntity vm = vms.findById(floating.getAssociatedVmId()).orElse(null);
      if (vm == null || vm.getStatus() == VmStatus.DELETED) {
        continue;
      }
      String requested = floating.getAssociatedPrivateIp();
      String address = inAnySubnet(requested, active) ? requested : address(vm, active);
      if (address != null) {
        associations.add(
            new FloatingAssociation(
                floating.getId(), floating.getIpAddress(), address, vm.getId()));
      }
    }
    return List.copyOf(associations);
  }

  private List<EdgeVpnTunnel> tunnels(UUID vpcId, UUID datacenterId) {
    return vpnTunnels.findByVpcId(vpcId).stream()
        .filter(tunnel -> datacenterId.equals(tunnel.getFloatingIp().getDatacenter().getId()))
        .map(
            tunnel ->
                new EdgeVpnTunnel(
                    tunnel.getId(),
                    tunnel.getFloatingIp().getIpAddress(),
                    tunnel.getPeerAddress(),
                    tunnel.getPeerId() == null ? tunnel.getPeerAddress() : tunnel.getPeerId(),
                    List.of(tunnel.getVpc().getCidr()),
                    tunnel.getRemoteCidrs(),
                    tunnel.getPreSharedKeyVersion(),
                    tunnel.getPreSharedKey()))
        .toList();
  }

  private EdgeLoadBalancer loadBalancer(
      LoadBalancerEntity entity, List<SubnetEntity> active, Map<UUID, String> health) {
    List<EdgeTarget> members = new ArrayList<>();
    for (LoadBalancerTargetEntity target :
        targets.findByLoadBalancerIdOrderByCreatedAt(entity.getId())) {
      String address = target.getIpAddress();
      boolean healthy = true;
      if (target.getVmId() != null) {
        VmEntity vm = vms.findById(target.getVmId()).orElse(null);
        healthy = vm != null && vm.getStatus() == VmStatus.ACTIVE;
        if (address == null && vm != null) {
          address = address(vm, active);
        }
      }
      healthy = healthy && inAnySubnet(address, active);
      health.put(target.getId(), healthy ? "HEALTHY" : "UNHEALTHY");
      if (healthy) {
        members.add(new EdgeTarget(address, target.getPort(), target.getWeight()));
      }
    }
    List<EdgeListener> open = new ArrayList<>();
    for (LoadBalancerListenerEntity listener :
        listeners.findByLoadBalancerIdOrderByPort(entity.getId())) {
      open.add(
          new EdgeListener(
              listener.getProtocol(), listener.getPort(), listener.getTargetPort(), members));
    }
    return new EdgeLoadBalancer(
        entity.getId(),
        entity.getScheme().name(),
        entity.getFloatingIp() == null ? null : entity.getFloatingIp().getIpAddress(),
        open);
  }

  private static String address(VmEntity vm, List<SubnetEntity> active) {
    if (vm.getIpAddresses() == null) {
      return null;
    }
    return vm.getIpAddresses().stream()
        .filter(
            address ->
                active.stream()
                    .filter(subnet -> subnet.getId().equals(vm.getSubnetId()))
                    .anyMatch(subnet -> Ipv4.contains(subnet.getCidr(), address)))
        .findFirst()
        .orElse(null);
  }

  private static boolean inAnySubnet(String address, List<SubnetEntity> active) {
    return active.stream().anyMatch(subnet -> Ipv4.contains(subnet.getCidr(), address));
  }

  private static boolean inDatacenter(SubnetEntity subnet, UUID datacenterId) {
    return subnet != null && datacenterId.equals(subnet.getDatacenter().getId());
  }
}
