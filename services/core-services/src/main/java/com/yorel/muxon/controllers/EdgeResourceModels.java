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
package com.yorel.muxon.controllers;

import com.yorel.muxon.api.model.FloatingIp;
import com.yorel.muxon.api.model.FloatingIpStatus;
import com.yorel.muxon.api.model.InternetGateway;
import com.yorel.muxon.api.model.LbScheme;
import com.yorel.muxon.api.model.LoadBalancer;
import com.yorel.muxon.api.model.LoadBalancerListener;
import com.yorel.muxon.api.model.LoadBalancerTarget;
import com.yorel.muxon.api.model.NatGateway;
import com.yorel.muxon.api.model.VpnConnectionState;
import com.yorel.muxon.api.model.VpnTunnel;
import com.yorel.muxon.api.model.VpnTunnelStatus;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.InternetGatewayEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity;
import com.yorel.muxon.db.model.LoadBalancerListenerEntity;
import com.yorel.muxon.db.model.LoadBalancerTargetEntity;
import com.yorel.muxon.db.model.NatGatewayEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.VpnTunnelEntity;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * API models of gateways, floating IPs, load balancers, and VPN tunnels.
 *
 * <p>The entities must not be returned themselves: they lead to the datacenter and its provider,
 * which a tenant must not see, and in a circle back again.
 */
final class EdgeResourceModels {

  private EdgeResourceModels() {}

  static InternetGateway toModel(InternetGatewayEntity entity) {
    InternetGateway model = new InternetGateway();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setName(entity.getName());
    model.setStatus(entity.getStatus());
    model.setNetworkEdgeNodeId(id(entity.getNetworkEdgeNode(), NetworkEdgeNodeEntity::getId));
    model.setHaMode(entity.getHaMode());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static NatGateway toModel(NatGatewayEntity entity) {
    NatGateway model = new NatGateway();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setSubnetId(entity.getSubnet().getId());
    model.setName(entity.getName());
    model.setFloatingIpId(id(entity.getFloatingIp(), FloatingIpEntity::getId));
    model.setStatus(entity.getStatus());
    model.setNetworkEdgeNodeId(id(entity.getNetworkEdgeNode(), NetworkEdgeNodeEntity::getId));
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static FloatingIp toModel(FloatingIpEntity entity) {
    FloatingIp model = new FloatingIp();
    model.setId(entity.getId());
    model.setTenantId(entity.getTenant().getId());
    model.setDatacenterId(entity.getDatacenter().getId());
    model.setIpAddress(entity.getIpAddress());
    model.setStatus(FloatingIpStatus.fromValue(entity.getStatus().name()));
    model.setAssociatedVmId(entity.getAssociatedVmId());
    model.setAssociatedPrivateIp(entity.getAssociatedPrivateIp());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static LoadBalancer toModel(LoadBalancerEntity entity) {
    LoadBalancer model = new LoadBalancer();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setSubnetId(entity.getSubnet().getId());
    model.setName(entity.getName());
    model.setScheme(LbScheme.fromValue(entity.getScheme().name()));
    model.setFloatingIpId(id(entity.getFloatingIp(), FloatingIpEntity::getId));
    model.setStatus(entity.getStatus());
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  static LoadBalancerListener toModel(LoadBalancerListenerEntity entity) {
    LoadBalancerListener model = new LoadBalancerListener();
    model.setId(entity.getId());
    model.setLoadBalancerId(entity.getLoadBalancer().getId());
    model.setProtocol(LoadBalancerListener.ProtocolEnum.fromValue(entity.getProtocol()));
    model.setPort(entity.getPort());
    model.setTargetPort(entity.getTargetPort());
    model.setCreatedAt(time(entity.getCreatedAt()));
    return model;
  }

  static LoadBalancerTarget toModel(LoadBalancerTargetEntity entity) {
    LoadBalancerTarget model = new LoadBalancerTarget();
    model.setId(entity.getId());
    model.setLoadBalancerId(entity.getLoadBalancer().getId());
    model.setVmId(entity.getVmId());
    model.setIpAddress(entity.getIpAddress());
    model.setPort(entity.getPort());
    model.setWeight(entity.getWeight());
    model.setStatus(LoadBalancerTarget.StatusEnum.fromValue(entity.getStatus()));
    model.setCreatedAt(time(entity.getCreatedAt()));
    return model;
  }

  static VpnTunnel toModel(VpnTunnelEntity entity) {
    VpnTunnel model = new VpnTunnel();
    model.setId(entity.getId());
    model.setVpcId(entity.getVpc().getId());
    model.setName(entity.getName());
    model.setType(VpnTunnel.TypeEnum.fromValue(entity.getType()));
    model.setFloatingIpId(entity.getFloatingIp().getId());
    model.setLocalAddress(entity.getFloatingIp().getIpAddress());
    model.setLocalCidrs(List.of(entity.getVpc().getCidr()));
    model.setPeerAddress(entity.getPeerAddress());
    model.setPeerId(entity.getPeerId() == null ? entity.getPeerAddress() : entity.getPeerId());
    model.setRemoteCidrs(entity.getRemoteCidrs());
    model.setPreSharedKeySet(true);
    model.setStatus(VpnTunnelStatus.fromValue(entity.getStatus()));
    model.setConnectionState(VpnConnectionState.fromValue(entity.getConnectionState()));
    model.setConnectionCheckedAt(time(entity.getConnectionCheckedAt()));
    model.setCreatedAt(time(entity.getCreatedAt()));
    model.setUpdatedAt(time(entity.getUpdatedAt()));
    return model;
  }

  private static <T> UUID id(T entity, Function<T, UUID> id) {
    return entity == null ? null : id.apply(entity);
  }

  private static OffsetDateTime time(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
