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
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FabricNetworksService {

  @Autowired private FabricNetworkRepository fabricNetworkRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  public List<FabricNetworkEntity> listByDatacenter(UUID datacenterId) {
    DatacenterEntity dc = getDatacenter(datacenterId);
    return fabricNetworkRepository.findByNodeClusterId(dc.getNodeCluster().getId());
  }

  @Transactional
  public FabricNetworkEntity create(
      UUID datacenterId,
      String name,
      FabricNetworkType type,
      FabricNetworkRole role,
      String externalId,
      Integer vlanId,
      String config) {
    if (role == null) {
      throw new IllegalArgumentException("role is required for fabric network creation");
    }
    if (config != null && !config.isBlank()) {
      try {
        FabricNetworkConfigCodec.parse(config);
      } catch (FabricConfigException e) {
        throw new FabricNetworkValidationException(e.getField(), e.getMessage());
      }
    }
    DatacenterEntity dc = getDatacenter(datacenterId);
    NodeClusterEntity cluster = dc.getNodeCluster();

    if (fabricNetworkRepository.existsByNodeClusterIdAndName(cluster.getId(), name)) {
      throw new IllegalStateException(
          "CONFLICT: Fabric network with name '" + name + "' already exists in this cluster");
    }

    FabricNetworkEntity entity = new FabricNetworkEntity();
    entity.setNodeCluster(cluster);
    entity.setName(name);
    entity.setType(type);
    entity.setRole(role);
    entity.setExternalId(externalId);
    entity.setVlanId(vlanId);
    entity.setConfig(config);
    entity.setStatus(FabricNetworkStatus.ACTIVE);
    return fabricNetworkRepository.save(entity);
  }

  public FabricNetworkEntity getById(UUID fabricNetworkId) {
    return fabricNetworkRepository
        .findById(fabricNetworkId)
        .orElseThrow(
            () -> new EntityNotFoundException("Fabric network not found: " + fabricNetworkId));
  }

  public void delete(UUID fabricNetworkId) {
    if (!fabricNetworkRepository.existsById(fabricNetworkId)) {
      throw new EntityNotFoundException("Fabric network not found: " + fabricNetworkId);
    }
    fabricNetworkRepository.deleteById(fabricNetworkId);
  }

  public List<FabricNetworkEntity> findActiveTenantOverlayNetworks(UUID datacenterId) {
    DatacenterEntity dc = getDatacenter(datacenterId);
    return fabricNetworkRepository.findActiveByNodeClusterIdAndRole(
        dc.getNodeCluster().getId(), FabricNetworkRole.TENANT_OVERLAY);
  }

  private DatacenterEntity getDatacenter(UUID datacenterId) {
    return datacenterRepository
        .findByIdWithNodeClusterAndProvider(datacenterId)
        .orElseThrow(() -> new EntityNotFoundException("Datacenter not found: " + datacenterId));
  }
}
