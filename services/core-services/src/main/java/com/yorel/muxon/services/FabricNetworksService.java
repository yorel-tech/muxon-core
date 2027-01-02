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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.FabricConfigException;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.proxmox.ProxmoxNetworkProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import jakarta.persistence.EntityNotFoundException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FabricNetworksService {

  @Autowired private FabricNetworkRepository fabricNetworkRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private SubnetRepository subnetRepository;

  @Autowired private AfterCommitCommandSender commandSender;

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
    FabricNetworkConfig.Sdn managed = null;
    if (config != null && !config.isBlank()) {
      try {
        if (FabricNetworkConfigCodec.parse(config) instanceof FabricNetworkConfig.Sdn sdn
            && sdn.manageZone()) {
          managed = sdn;
        }
      } catch (FabricConfigException e) {
        throw new FabricNetworkValidationException(e.getField(), e.getMessage());
      }
    }
    DatacenterEntity dc = getDatacenter(datacenterId);
    NodeClusterEntity cluster = dc.getNodeCluster();
    if (managed != null) {
      requireManageable(managed, type, role, externalId, cluster);
    }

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
    if (managed == null) {
      entity.setStatus(FabricNetworkStatus.ACTIVE);
      return fabricNetworkRepository.save(entity);
    }
    entity.setStatus(FabricNetworkStatus.INACTIVE);
    entity.setManagedZone(true);
    FabricNetworkEntity saved = fabricNetworkRepository.save(entity);
    // The name comes from the ID, so that it is the same on every attempt.
    String zone = ProxmoxNetworkProvider.managedZoneName(saved.getId());
    saved.setExternalId(zone);
    saved.setConfig(
        FabricNetworkConfigCodec.serialize(
            new FabricNetworkConfig.Sdn(
                zone,
                managed.zoneType(),
                managed.underlayBridge(),
                managed.mtu(),
                managed.addressService(),
                true)));
    saved = fabricNetworkRepository.save(saved);
    commandSender.send(command(saved, false));
    return saved;
  }

  private static void requireManageable(
      FabricNetworkConfig.Sdn config,
      FabricNetworkType type,
      FabricNetworkRole role,
      String externalId,
      NodeClusterEntity cluster) {
    if (cluster.getProvider() == null || cluster.getProvider().getType() != ProviderType.PROXMOX) {
      throw new FabricNetworkValidationException(
          "manageZone", "Muxon creates zones only on Proxmox");
    }
    if (!"vxlan".equals(config.zoneType()) || type != FabricNetworkType.VXLAN) {
      throw new FabricNetworkValidationException(
          "zoneType", "Muxon creates only VXLAN zones. Use type VXLAN and zoneType vxlan");
    }
    if (role != FabricNetworkRole.TENANT_OVERLAY) {
      throw new FabricNetworkValidationException(
          "role", "Muxon creates zones only for the networks of tenants, role TENANT_OVERLAY");
    }
    if (config.zoneId() != null || (externalId != null && !externalId.isBlank())) {
      throw new FabricNetworkValidationException(
          "zoneId",
          "Muxon chooses the name of a zone that it manages. Leave zoneId and externalId out, or"
              + " use an existing zone with manageZone false");
    }
  }

  /** Lets the worker make the cluster match the managed network, or delete its zone. */
  static CommandMessage command(FabricNetworkEntity network, boolean periodic) {
    Map<String, Object> payload = new HashMap<>();
    payload.put(NetworkQueuePayloadKeys.FABRIC_NETWORK_ID, network.getId().toString());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, 1);
    payload.put(NetworkQueuePayloadKeys.PERIODIC, periodic);
    return CommandMessage.builder()
        .queueType(
            network.isDeleting()
                ? NetworkQueueCommands.FABRIC_DELETE
                : NetworkQueueCommands.FABRIC_PROVISION)
        .entityType(EntityType.FABRIC_NETWORK)
        .entityId(network.getId())
        .payload(payload)
        .metadata(Map.of())
        .source("core-services")
        .actorType("SYSTEM")
        .actorService("fabric-networks")
        .createdAt(Instant.now())
        .build();
  }

  /** Tries to create or adjust the managed zone again, without waiting for the periodic run. */
  @Transactional
  public FabricNetworkEntity provisionAgain(UUID datacenterId, UUID fabricNetworkId) {
    FabricNetworkEntity network = lock(datacenterId, fabricNetworkId);
    if (!network.isManagedZone()) {
      throw new IllegalStateException(
          "Muxon does not manage the zone of " + network.getName() + ", so it cannot change it");
    }
    network.setLastError(null);
    commandSender.send(command(network, false));
    return fabricNetworkRepository.save(network);
  }

  private FabricNetworkEntity lock(UUID datacenterId, UUID fabricNetworkId) {
    UUID clusterId = getDatacenter(datacenterId).getNodeCluster().getId();
    return fabricNetworkRepository
        .findByIdForUpdate(fabricNetworkId)
        .filter(network -> clusterId.equals(network.getNodeCluster().getId()))
        .orElseThrow(
            () -> new EntityNotFoundException("Fabric network not found: " + fabricNetworkId));
  }

  public FabricNetworkEntity getById(UUID fabricNetworkId) {
    return fabricNetworkRepository
        .findById(fabricNetworkId)
        .orElseThrow(
            () -> new EntityNotFoundException("Fabric network not found: " + fabricNetworkId));
  }

  /** Deletes the network at once, or after its zone when Muxon manages that. */
  @Transactional
  public void delete(UUID datacenterId, UUID fabricNetworkId) {
    FabricNetworkEntity network = lock(datacenterId, fabricNetworkId);
    long used = subnetRepository.countByFabricNetworkId(fabricNetworkId);
    if (used > 0) {
      throw new IllegalStateException(
          "CONFLICT: "
              + used
              + (used == 1 ? " subnet uses" : " subnets use")
              + " the provider network "
              + network.getName()
              + ". Delete "
              + (used == 1 ? "it" : "them")
              + " first.");
    }
    if (!network.isManagedZone()) {
      fabricNetworkRepository.delete(network);
      return;
    }
    network.setDeleting(true);
    network.setStatus(FabricNetworkStatus.INACTIVE);
    network.setLastError(null);
    fabricNetworkRepository.save(network);
    commandSender.send(command(network, false));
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
