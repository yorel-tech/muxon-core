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

import com.yorel.muxon.db.model.RouteTableEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity;
import com.yorel.muxon.db.model.RouteTableEntryEntity.RouteTargetType;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.RouteTableEntryRepository;
import com.yorel.muxon.db.repository.RouteTableRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.db.repository.VpnTunnelRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RouteTablesService {

  @Autowired private RouteTableRepository routeTableRepository;

  @Autowired private RouteTableEntryRepository routeTableEntryRepository;

  @Autowired private VpcRepository vpcRepository;

  @Autowired private VpnTunnelRepository vpnTunnelRepository;

  @Autowired(required = false)
  private EdgeReconcileTriggers edgeReconcileTriggers;

  public List<RouteTableEntity> listByVpc(UUID vpcId) {
    return routeTableRepository.findByVpcId(vpcId);
  }

  @Transactional
  public RouteTableEntity create(UUID vpcId, String name) {
    VpcEntity vpc =
        vpcRepository
            .findById(vpcId)
            .orElseThrow(() -> new EntityNotFoundException("VPC not found: " + vpcId));
    RouteTableEntity entity = new RouteTableEntity();
    entity.setVpc(vpc);
    entity.setName(name);
    entity.setMain(false);
    RouteTableEntity saved = routeTableRepository.save(entity);
    reconcile(vpcId);
    return saved;
  }

  public RouteTableEntity getById(UUID routeTableId) {
    return routeTableRepository
        .findById(routeTableId)
        .orElseThrow(() -> new EntityNotFoundException("Route table not found: " + routeTableId));
  }

  /** The route table, if it belongs to this VPC and the VPC to this tenant. */
  public RouteTableEntity getInVpc(UUID tenantId, UUID vpcId, UUID routeTableId) {
    return routeTableRepository
        .findById(routeTableId)
        .filter(table -> table.getVpc().getId().equals(vpcId))
        .filter(table -> vpcRepository.existsByIdAndTenantId(vpcId, tenantId))
        .orElseThrow(() -> new EntityNotFoundException("Route table not found: " + routeTableId));
  }

  @Transactional
  public void delete(UUID routeTableId) {
    RouteTableEntity entity = getById(routeTableId);
    if (entity.isMain()) {
      throw new IllegalStateException("CONFLICT: Cannot delete the main route table");
    }
    routeTableRepository.deleteById(routeTableId);
    if (entity.getVpc() != null) {
      reconcile(entity.getVpc().getId());
    }
  }

  public List<RouteTableEntryEntity> listEntries(UUID routeTableId) {
    return routeTableEntryRepository.findByRouteTableId(routeTableId);
  }

  @Transactional
  public RouteTableEntryEntity addEntry(
      UUID routeTableId, String destinationCidr, RouteTargetType targetType, UUID targetId) {
    RouteTableEntity rt = getById(routeTableId);
    requireNoTunnel(rt, destinationCidr);
    RouteTableEntryEntity entry = new RouteTableEntryEntity();
    entry.setRouteTable(rt);
    entry.setDestinationCidr(destinationCidr);
    entry.setTargetType(targetType);
    entry.setTargetId(targetId);
    RouteTableEntryEntity saved = routeTableEntryRepository.save(entry);
    if (rt.getVpc() != null) {
      reconcile(rt.getVpc().getId());
    }
    return saved;
  }

  @Transactional
  public void deleteEntry(UUID routeTableId, UUID entryId) {
    RouteTableEntryEntity entry =
        routeTableEntryRepository
            .findById(entryId)
            .filter(found -> found.getRouteTable().getId().equals(routeTableId))
            .orElseThrow(
                () -> new EntityNotFoundException("Route table entry not found: " + entryId));
    UUID vpcId = entry.getRouteTable().getVpc().getId();
    routeTableEntryRepository.deleteById(entryId);
    reconcile(vpcId);
  }

  /** A VPN tunnel brings its own routes, and a destination can have only one target. */
  private void requireNoTunnel(RouteTableEntity table, String destinationCidr) {
    if (table.getVpc() != null
        && vpnTunnelRepository.findByVpcId(table.getVpc().getId()).stream()
            .anyMatch(tunnel -> tunnel.getRemoteCidrs().contains(destinationCidr))) {
      throw new IllegalStateException(
          "CONFLICT: " + destinationCidr + " is a remote network of the VPN tunnel of this VPC");
    }
  }

  private void reconcile(UUID vpcId) {
    if (edgeReconcileTriggers != null && vpcId != null) {
      edgeReconcileTriggers.afterChange(vpcId);
    }
  }
}
