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

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.FloatingIpEntity.FloatingIpStatus;
import com.yorel.muxon.db.model.InternetGatewayEntity;
import com.yorel.muxon.db.model.NatGatewayEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.PublicIpPoolEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.InternetGatewayRepository;
import com.yorel.muxon.db.repository.LoadBalancerRepository;
import com.yorel.muxon.db.repository.NatGatewayRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.events.FloatingIpChangedEvent;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.providers.network.Ipv4;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GatewaysService {

  @Autowired private InternetGatewayRepository igwRepository;

  @Autowired private NatGatewayRepository natRepository;

  @Autowired private FloatingIpRepository floatingIpRepository;

  @Autowired private VpcRepository vpcRepository;

  @Autowired private SubnetRepository subnetRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private TenantRepository tenantRepository;

  @Autowired private NetworkEdgeNodesService edgeNodesService;

  @Autowired private PublicIpPoolsService poolsService;

  @Autowired private VmRepository vmRepository;

  @Autowired private LoadBalancerRepository loadBalancerRepository;

  @Autowired private VpnTunnelRepository vpnTunnelRepository;

  @Autowired private ApplicationEventPublisher eventPublisher;

  @Autowired(required = false)
  private EdgeReconcileTriggers edgeReconcileTriggers;

  // ─── Internet Gateways ────────────────────────────────────────────────────

  public Optional<InternetGatewayEntity> getInternetGateway(UUID tenantId, UUID vpcId) {
    requireVpc(tenantId, vpcId);
    return igwRepository.findByVpcId(vpcId);
  }

  @Transactional
  public InternetGatewayEntity createInternetGateway(UUID tenantId, UUID vpcId, String name) {
    VpcEntity vpc = requireVpc(tenantId, vpcId);

    if (igwRepository.existsByVpcId(vpcId)) {
      throw new IllegalStateException("CONFLICT: Internet gateway already exists for VPC " + vpcId);
    }

    // Find active edge node in the VPC's datacenter (subnets carry datacenter, use first subnet's
    // datacenter)
    List<SubnetEntity> subnets = subnetRepository.findByVpcId(vpcId);
    UUID datacenterId = subnets.isEmpty() ? null : subnets.get(0).getDatacenter().getId();

    NetworkEdgeNodeEntity edgeNode = null;
    if (datacenterId != null) {
      edgeNode =
          edgeNodesService
              .findActiveEdgeNode(datacenterId)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "UNPROCESSABLE: No active network edge node available in datacenter "
                              + datacenterId));
    }

    InternetGatewayEntity entity = new InternetGatewayEntity();
    entity.setVpc(vpc);
    entity.setName(name);
    entity.setStatus("PENDING");
    entity.setNetworkEdgeNode(edgeNode);
    InternetGatewayEntity saved = igwRepository.save(entity);
    reconcile(vpcId);
    return saved;
  }

  @Transactional
  public void deleteInternetGateway(UUID tenantId, UUID vpcId) {
    requireVpc(tenantId, vpcId);
    InternetGatewayEntity igw =
        igwRepository
            .findByVpcId(vpcId)
            .orElseThrow(
                () -> new EntityNotFoundException("Internet gateway not found for VPC: " + vpcId));
    igwRepository.delete(igw);
    reconcile(vpcId);
  }

  // ─── NAT Gateways ─────────────────────────────────────────────────────────

  public List<NatGatewayEntity> listNatGateways(UUID tenantId, UUID vpcId) {
    requireVpc(tenantId, vpcId);
    return natRepository.findByVpcId(vpcId);
  }

  @Transactional
  public NatGatewayEntity createNatGateway(
      UUID tenantId, UUID vpcId, String name, UUID subnetId, UUID floatingIpId) {
    VpcEntity vpc = requireVpc(tenantId, vpcId);
    SubnetEntity subnet =
        subnetRepository
            .findById(subnetId)
            .filter(found -> found.getVpc().getId().equals(vpcId))
            .orElseThrow(() -> new EntityNotFoundException("Subnet not found: " + subnetId));

    if (!subnet.isPublic()) {
      throw new IllegalArgumentException(
          "UNPROCESSABLE: NAT gateway must be placed in a public subnet");
    }

    FloatingIpEntity floatingIp =
        requireUnusedFloatingIp(tenantId, subnet.getDatacenter().getId(), floatingIpId);

    NetworkEdgeNodeEntity edgeNode =
        edgeNodesService.findActiveEdgeNode(subnet.getDatacenter().getId()).orElse(null);

    NatGatewayEntity entity = new NatGatewayEntity();
    entity.setVpc(vpc);
    entity.setSubnet(subnet);
    entity.setFloatingIp(floatingIp);
    entity.setName(name);
    entity.setStatus("PENDING");
    entity.setNetworkEdgeNode(edgeNode);
    NatGatewayEntity saved = natRepository.save(entity);
    reconcile(vpcId);
    return saved;
  }

  public NatGatewayEntity getNatGateway(UUID tenantId, UUID vpcId, UUID natGatewayId) {
    requireVpc(tenantId, vpcId);
    return natRepository
        .findById(natGatewayId)
        .filter(nat -> nat.getVpc().getId().equals(vpcId))
        .orElseThrow(() -> new EntityNotFoundException("NAT gateway not found: " + natGatewayId));
  }

  @Transactional
  public void deleteNatGateway(UUID tenantId, UUID vpcId, UUID natGatewayId) {
    natRepository.delete(getNatGateway(tenantId, vpcId, natGatewayId));
    reconcile(vpcId);
  }

  // ─── Floating IPs ─────────────────────────────────────────────────────────

  public List<FloatingIpEntity> listFloatingIps(UUID tenantId, UUID datacenterId) {
    return floatingIpRepository.findByTenantIdAndDatacenterId(tenantId, datacenterId);
  }

  @Transactional
  public FloatingIpEntity allocateFloatingIp(UUID tenantId, UUID datacenterId) {
    TenantEntity tenant =
        tenantRepository
            .findById(tenantId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant not found: " + tenantId));
    DatacenterEntity dc =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () -> new EntityNotFoundException("Datacenter not found: " + datacenterId));

    PublicIpPoolEntity pool = null;
    String ip = null;
    for (PublicIpPoolEntity candidate : poolsService.listByDatacenter(datacenterId)) {
      if ("ACTIVE".equals(candidate.getStatus())
          && candidate.getAllocatedIps() < candidate.getTotalIps()) {
        pool = candidate;
        ip = poolsService.takeAddress(candidate.getId()).orElse(null);
      }
      if (ip != null) {
        break;
      }
    }
    if (ip == null) {
      throw new IllegalStateException(
          "POOL_EXHAUSTED: No available public IPs in datacenter " + datacenterId);
    }

    FloatingIpEntity entity = new FloatingIpEntity();
    entity.setTenant(tenant);
    entity.setDatacenter(dc);
    entity.setPublicIpPool(pool);
    entity.setIpAddress(ip);
    entity.setStatus(FloatingIpStatus.AVAILABLE);
    FloatingIpEntity saved = floatingIpRepository.save(entity);
    eventPublisher.publishEvent(FloatingIpChangedEvent.of(saved, true));
    return saved;
  }

  public FloatingIpEntity getFloatingIp(UUID tenantId, UUID floatingIpId) {
    return floatingIpRepository
        .findById(floatingIpId)
        .filter(floatingIp -> floatingIp.getTenant().getId().equals(tenantId))
        .orElseThrow(() -> new EntityNotFoundException("Floating IP not found: " + floatingIpId));
  }

  @Transactional
  public FloatingIpEntity associateFloatingIp(
      UUID tenantId, UUID floatingIpId, UUID vmId, String privateIp) {
    FloatingIpEntity entity = getFloatingIp(tenantId, floatingIpId);
    requireNoGateway(floatingIpId);
    VmEntity vm =
        vmRepository
            .findByIdAndTenantId(vmId, tenantId)
            .orElseThrow(() -> new EntityNotFoundException("VM not found: " + vmId));
    SubnetEntity subnet =
        vm.getSubnetId() == null ? null : subnetRepository.findById(vm.getSubnetId()).orElse(null);
    if (subnet == null || !subnet.getDatacenter().getId().equals(entity.getDatacenter().getId())) {
      throw new IllegalArgumentException(
          "UNPROCESSABLE: VM " + vmId + " has no subnet in the datacenter of the floating IP");
    }
    if (privateIp != null && !Ipv4.contains(subnet.getCidr(), privateIp)) {
      throw new IllegalArgumentException(
          "UNPROCESSABLE: privateIp must be an address in the subnet of the VM");
    }
    floatingIpRepository
        .findByAssociatedVmId(vmId)
        .filter(other -> !other.getId().equals(floatingIpId))
        .ifPresent(
            other -> {
              throw new IllegalStateException(
                  "CONFLICT: VM " + vmId + " already has floating IP " + other.getIpAddress());
            });
    UUID previousVmId = entity.getAssociatedVmId();
    entity.setAssociatedVmId(vmId);
    entity.setAssociatedPrivateIp(privateIp);
    entity.setStatus(FloatingIpStatus.ASSOCIATED);
    FloatingIpEntity saved = floatingIpRepository.save(entity);
    reconcileVm(previousVmId);
    reconcileVm(vmId);
    return saved;
  }

  @Transactional
  public FloatingIpEntity disassociateFloatingIp(UUID tenantId, UUID floatingIpId) {
    FloatingIpEntity entity = getFloatingIp(tenantId, floatingIpId);
    UUID vmId = entity.getAssociatedVmId();
    entity.setAssociatedVmId(null);
    entity.setAssociatedPrivateIp(null);
    entity.setStatus(FloatingIpStatus.AVAILABLE);
    FloatingIpEntity saved = floatingIpRepository.save(entity);
    reconcileVm(vmId);
    return saved;
  }

  @Transactional
  public void releaseFloatingIp(UUID tenantId, UUID floatingIpId) {
    FloatingIpEntity entity = getFloatingIp(tenantId, floatingIpId);
    requireNoGateway(floatingIpId);
    UUID vmId = entity.getAssociatedVmId();
    poolsService.decrementAllocated(entity.getPublicIpPool().getId());
    floatingIpRepository.delete(entity);
    eventPublisher.publishEvent(FloatingIpChangedEvent.of(entity, false));
    reconcileVm(vmId);
  }

  /** A floating IP of the tenant that nothing uses yet, for a gateway, load balancer or tunnel. */
  FloatingIpEntity requireUnusedFloatingIp(UUID tenantId, UUID datacenterId, UUID floatingIpId) {
    FloatingIpEntity floatingIp = getFloatingIp(tenantId, floatingIpId);
    if (!floatingIp.getDatacenter().getId().equals(datacenterId)) {
      throw new IllegalArgumentException(
          "UNPROCESSABLE: floating IP " + floatingIpId + " is in another datacenter");
    }
    if (floatingIp.getAssociatedVmId() != null) {
      throw new IllegalStateException(
          "CONFLICT: floating IP " + floatingIpId + " is associated with a VM");
    }
    requireNoGateway(floatingIpId);
    return floatingIp;
  }

  private void requireNoGateway(UUID floatingIpId) {
    if (natRepository.existsByFloatingIpId(floatingIpId)
        || loadBalancerRepository.existsByFloatingIpId(floatingIpId)
        || vpnTunnelRepository.existsByFloatingIpId(floatingIpId)) {
      throw new IllegalStateException(
          "CONFLICT: floating IP "
              + floatingIpId
              + " is used by a NAT gateway, load balancer or VPN tunnel");
    }
  }

  private VpcEntity requireVpc(UUID tenantId, UUID vpcId) {
    return vpcRepository
        .findById(vpcId)
        .filter(vpc -> vpc.getTenant().getId().equals(tenantId))
        .orElseThrow(() -> new EntityNotFoundException("VPC not found: " + vpcId));
  }

  private void reconcile(UUID vpcId) {
    if (edgeReconcileTriggers != null && vpcId != null) {
      edgeReconcileTriggers.afterChange(vpcId);
    }
  }

  private void reconcileVm(UUID vmId) {
    if (vmId == null) {
      return;
    }
    vmRepository
        .findById(vmId)
        .map(vm -> vm.getSubnetId())
        .flatMap(subnetRepository::findById)
        .map(subnet -> subnet.getVpc())
        .filter(vpc -> vpc != null && vpc.getId() != null)
        .map(vpc -> vpc.getId())
        .ifPresent(this::reconcile);
  }
}
