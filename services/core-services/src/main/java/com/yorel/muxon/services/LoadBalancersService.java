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

import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity;
import com.yorel.muxon.db.model.LoadBalancerEntity.LbScheme;
import com.yorel.muxon.db.model.LoadBalancerListenerEntity;
import com.yorel.muxon.db.model.LoadBalancerTargetEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.LoadBalancerListenerRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.LoadBalancerTargetRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.providers.network.EdgeLoadBalancerReadiness;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.providers.network.Ipv4;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Saves load balancers with their listeners and targets. Every change asks for an edge
 * reconciliation, which also decides the status: a load balancer is {@code ACTIVE} only after the
 * edge node accepted it.
 */
@Service
public class LoadBalancersService {

  @Autowired private LoadBalancerRepository lbRepository;

  @Autowired private LoadBalancerListenerRepository listenerRepository;

  @Autowired private LoadBalancerTargetRepository targetRepository;

  @Autowired private VpcRepository vpcRepository;

  @Autowired private SubnetRepository subnetRepository;

  @Autowired private VmRepository vmRepository;

  @Autowired private GatewaysService gatewaysService;

  @Autowired(required = false)
  private EdgeReconcileTriggers edgeReconcileTriggers;

  public List<LoadBalancerEntity> listByVpc(UUID tenantId, UUID vpcId) {
    requireVpc(tenantId, vpcId);
    return lbRepository.findByVpcId(vpcId);
  }

  @Transactional
  public LoadBalancerEntity create(
      UUID tenantId, UUID vpcId, String name, UUID subnetId, LbScheme scheme, UUID floatingIpId) {
    VpcEntity vpc = requireVpc(tenantId, vpcId);
    SubnetEntity subnet =
        subnetRepository
            .findById(subnetId)
            .filter(found -> found.getVpc().getId().equals(vpcId))
            .orElseThrow(() -> new EntityNotFoundException("Subnet not found: " + subnetId));

    if (scheme == LbScheme.INTERNET_FACING && floatingIpId == null) {
      throw new IllegalArgumentException(
          "UNPROCESSABLE: INTERNET_FACING load balancer requires a floatingIpId");
    }

    LoadBalancerEntity entity = new LoadBalancerEntity();
    entity.setVpc(vpc);
    entity.setSubnet(subnet);
    entity.setName(name);
    entity.setScheme(scheme);
    if (floatingIpId != null) {
      FloatingIpEntity floatingIp =
          gatewaysService.requireUnusedFloatingIp(
              tenantId, subnet.getDatacenter().getId(), floatingIpId);
      entity.setFloatingIp(floatingIp);
    }
    entity.setStatus("PENDING");
    LoadBalancerEntity saved = lbRepository.save(entity);
    reconcile(vpcId);
    return saved;
  }

  public LoadBalancerEntity getById(UUID tenantId, UUID vpcId, UUID lbId) {
    requireVpc(tenantId, vpcId);
    return lbRepository
        .findById(lbId)
        .filter(lb -> lb.getVpc().getId().equals(vpcId))
        .orElseThrow(() -> new EntityNotFoundException("Load balancer not found: " + lbId));
  }

  @Transactional
  public void delete(UUID tenantId, UUID vpcId, UUID lbId) {
    lbRepository.delete(getById(tenantId, vpcId, lbId));
    reconcile(vpcId);
  }

  // ─── Listeners ────────────────────────────────────────────────────────────

  public List<LoadBalancerListenerEntity> listListeners(UUID tenantId, UUID vpcId, UUID lbId) {
    getById(tenantId, vpcId, lbId);
    return listenerRepository.findByLoadBalancerIdOrderByPort(lbId);
  }

  @Transactional
  public LoadBalancerListenerEntity addListener(
      UUID tenantId, UUID vpcId, UUID lbId, String protocol, int port, int targetPort) {
    LoadBalancerEntity lb = getById(tenantId, vpcId, lbId);
    String normalized = protocol == null ? "TCP" : protocol.toUpperCase(Locale.ROOT);
    if (!EdgeLoadBalancerReadiness.L4_PROTOCOLS.contains(normalized)) {
      throw new IllegalArgumentException("protocol must be TCP or UDP");
    }
    requirePort("port", port);
    requirePort("targetPort", targetPort);
    if (listenerRepository.findByLoadBalancerIdOrderByPort(lbId).stream()
        .anyMatch(other -> other.getPort() == port && normalized.equals(other.getProtocol()))) {
      throw new IllegalStateException(
          "CONFLICT: load balancer already listens on " + normalized + " port " + port);
    }
    LoadBalancerListenerEntity listener = new LoadBalancerListenerEntity();
    listener.setLoadBalancer(lb);
    listener.setProtocol(normalized);
    listener.setPort(port);
    listener.setTargetPort(targetPort);
    LoadBalancerListenerEntity saved = listenerRepository.save(listener);
    reconcile(vpcId);
    return saved;
  }

  @Transactional
  public void deleteListener(UUID tenantId, UUID vpcId, UUID lbId, UUID listenerId) {
    getById(tenantId, vpcId, lbId);
    listenerRepository.delete(
        listenerRepository
            .findById(listenerId)
            .filter(listener -> listener.getLoadBalancer().getId().equals(lbId))
            .orElseThrow(() -> new EntityNotFoundException("Listener not found: " + listenerId)));
    reconcile(vpcId);
  }

  // ─── Targets ──────────────────────────────────────────────────────────────

  public List<LoadBalancerTargetEntity> listTargets(UUID tenantId, UUID vpcId, UUID lbId) {
    getById(tenantId, vpcId, lbId);
    return targetRepository.findByLoadBalancerIdOrderByCreatedAt(lbId);
  }

  @Transactional
  public LoadBalancerTargetEntity addTarget(
      UUID tenantId, UUID vpcId, UUID lbId, UUID vmId, String ipAddress, int port, int weight) {
    LoadBalancerEntity lb = getById(tenantId, vpcId, lbId);
    requirePort("port", port);
    if (weight < 1 || weight > 1000) {
      throw new IllegalArgumentException("weight must be between 1 and 1000");
    }
    if (vmId == null && ipAddress == null) {
      throw new IllegalArgumentException("a target needs a vmId or an ipAddress");
    }
    List<SubnetEntity> reachable =
        subnetRepository.findByVpcIdAndDatacenterId(vpcId, lb.getSubnet().getDatacenter().getId());
    if (ipAddress != null
        && reachable.stream().noneMatch(s -> Ipv4.contains(s.getCidr(), ipAddress))) {
      throw new IllegalArgumentException(
          "ipAddress must be in a subnet of the VPC in the load balancer's datacenter");
    }
    if (vmId != null) {
      VmEntity vm =
          vmRepository
              .findByIdAndTenantId(vmId, tenantId)
              .orElseThrow(() -> new EntityNotFoundException("VM not found: " + vmId));
      Set<UUID> subnetIds = reachable.stream().map(SubnetEntity::getId).collect(Collectors.toSet());
      if (!subnetIds.contains(vm.getSubnetId())) {
        throw new IllegalArgumentException(
            "VM must be in a subnet of the VPC in the load balancer's datacenter");
      }
    }
    LoadBalancerTargetEntity target = new LoadBalancerTargetEntity();
    target.setLoadBalancer(lb);
    target.setVmId(vmId);
    target.setIpAddress(ipAddress);
    target.setPort(port);
    target.setWeight(weight);
    // Reconciliation sets HEALTHY once it has seen the VM running with an address.
    target.setStatus("UNHEALTHY");
    LoadBalancerTargetEntity saved = targetRepository.save(target);
    reconcile(vpcId);
    return saved;
  }

  @Transactional
  public void deleteTarget(UUID tenantId, UUID vpcId, UUID lbId, UUID targetId) {
    getById(tenantId, vpcId, lbId);
    targetRepository.delete(
        targetRepository
            .findById(targetId)
            .filter(target -> target.getLoadBalancer().getId().equals(lbId))
            .orElseThrow(() -> new EntityNotFoundException("Target not found: " + targetId)));
    reconcile(vpcId);
  }

  private void reconcile(UUID vpcId) {
    if (edgeReconcileTriggers != null) {
      edgeReconcileTriggers.afterChange(vpcId);
    }
  }

  private VpcEntity requireVpc(UUID tenantId, UUID vpcId) {
    return vpcRepository
        .findById(vpcId)
        .filter(vpc -> vpc.getTenant().getId().equals(tenantId))
        .orElseThrow(() -> new EntityNotFoundException("VPC not found: " + vpcId));
  }

  private static void requirePort(String field, int port) {
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException(field + " must be between 1 and 65535");
    }
  }
}
