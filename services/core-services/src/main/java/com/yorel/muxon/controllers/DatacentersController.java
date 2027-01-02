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

import com.yorel.muxon.api.DatacentersApi;
import com.yorel.muxon.api.model.Datacenter;
import com.yorel.muxon.api.model.DatacenterCapacity;
import com.yorel.muxon.api.model.DatacenterCapacitySummary;
import com.yorel.muxon.api.model.DatacenterCreate;
import com.yorel.muxon.api.model.DatacenterList;
import com.yorel.muxon.api.model.DatacenterNetworkCapabilities;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DatacenterUpdate;
import com.yorel.muxon.api.model.FabricNetwork;
import com.yorel.muxon.api.model.FabricNetworkCreate;
import com.yorel.muxon.api.model.FabricNetworkPeer;
import com.yorel.muxon.api.model.FabricNetworkRole;
import com.yorel.muxon.api.model.FabricNetworkType;
import com.yorel.muxon.api.model.NetworkEdgeNode;
import com.yorel.muxon.api.model.NetworkEdgeNodeCreate;
import com.yorel.muxon.api.model.NetworkEdgeNodeStatus;
import com.yorel.muxon.api.model.NetworkEdgeNodeType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.PublicIpPool;
import com.yorel.muxon.api.model.PublicIpPoolCreate;
import com.yorel.muxon.api.model.StorageClassValidationResult;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.DatacenterNetworkCapabilitiesEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.PublicIpPoolEntity;
import com.yorel.muxon.services.DatacenterNetworkCapabilitiesService;
import com.yorel.muxon.services.DatacentersService;
import com.yorel.muxon.services.FabricNetworksService;
import com.yorel.muxon.services.NetworkEdgeNodesService;
import com.yorel.muxon.services.PublicIpPoolsService;
import com.yorel.muxon.services.capacity.DatacenterCapacityService;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
public class DatacentersController implements DatacentersApi {

  @Autowired private DatacentersService datacentersService;

  @Autowired private DatacenterCapacityService capacity;

  @Autowired private FabricNetworksService fabricNetworksService;

  @Autowired private PublicIpPoolsService publicIpPoolsService;

  @Autowired private NetworkEdgeNodesService edgeNodesService;

  @Autowired private DatacenterNetworkCapabilitiesService capabilitiesService;

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<Datacenter> createDatacenter(DatacenterCreate datacenterCreate) {
    Datacenter datacenter = datacentersService.createDatacenter(datacenterCreate);
    return ResponseEntity.status(201).body(datacenter);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_MANAGE)
  public ResponseEntity<Void> deleteDatacenter(UUID datacenterId) {
    datacentersService.deleteDatacenter(datacenterId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<Datacenter> getDatacenter(UUID datacenterId) {
    Datacenter datacenter = datacentersService.getDatacenter(datacenterId);
    return ResponseEntity.ok(datacenter);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<DatacenterCapacitySummary> getDatacenterCapacitySummary(UUID datacenterId) {
    return ResponseEntity.ok(capacity.summary(datacenterId));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<DatacenterSettings> getDatacenterSettings(UUID datacenterId) {
    DatacenterSettings settings = datacentersService.getDatacenterSettings(datacenterId);
    return ResponseEntity.ok(settings);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<DatacenterList> listDatacenters(
      Integer page, Integer perPage, ProviderType providerType) {
    DatacenterList datacenterList = datacentersService.listDatacenters(page, perPage, providerType);
    return ResponseEntity.ok(datacenterList);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_EDIT)
  public ResponseEntity<Datacenter> replaceDatacenter(
      UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    Datacenter datacenter = datacentersService.replaceDatacenter(datacenterId, datacenterUpdate);
    return ResponseEntity.ok(datacenter);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_EDIT)
  public ResponseEntity<DatacenterSettings> replaceDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    DatacenterSettings settings =
        datacentersService.replaceDatacenterSettings(datacenterId, datacenterSettings);
    return ResponseEntity.ok(settings);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_EDIT)
  public ResponseEntity<Datacenter> updateDatacenter(
      UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    Datacenter datacenter = datacentersService.updateDatacenter(datacenterId, datacenterUpdate);
    return ResponseEntity.ok(datacenter);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_EDIT)
  public ResponseEntity<DatacenterSettings> updateDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    DatacenterSettings settings =
        datacentersService.updateDatacenterSettings(datacenterId, datacenterSettings);
    return ResponseEntity.ok(settings);
  }

  // @PutMapping("/datacenters/{datacenterId}/capacity")
  public ResponseEntity<DatacenterCapacity> updateDatacenterCapacity(
      UUID datacenterId, DatacenterCapacity capacity) {
    DatacenterCapacity updated =
        datacentersService.updateDatacenterCapacity(datacenterId, capacity);
    return ResponseEntity.ok(updated);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<java.util.List<String>> getDatacenterStorageClasses(UUID datacenterId) {
    java.util.List<String> storageClasses =
        datacentersService.getAvailableStorageClasses(datacenterId);
    return ResponseEntity.ok(storageClasses);
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<StorageClassValidationResult> validateDatacenterStorageClasses(
      UUID datacenterId, java.util.List<String> requestBody) {
    StorageClassValidationResult result =
        datacentersService.validateDatacenterStorageClasses(datacenterId, requestBody);
    return ResponseEntity.ok(result);
  }

  // ── Fabric networks ──────────────────────────────────────────────────────

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<List<FabricNetwork>> listFabricNetworks(UUID datacenterId) {
    return ResponseEntity.ok(
        fabricNetworksService.listByDatacenter(datacenterId).stream()
            .map(this::toFabricNetwork)
            .toList());
  }

  @Override
  @RequiresPermission(Permission.Actions.FABRIC_NETWORK_MANAGE)
  public ResponseEntity<FabricNetwork> createFabricNetwork(
      UUID datacenterId, FabricNetworkCreate create) {
    FabricNetworkEntity entity =
        fabricNetworksService.create(
            datacenterId,
            create.getName(),
            FabricNetworkEntity.FabricNetworkType.valueOf(create.getType().name()),
            FabricNetworkEntity.FabricNetworkRole.valueOf(create.getRole().name()),
            create.getExternalId(),
            create.getVlanId(),
            toConfigJson(create.getConfig()));
    return ResponseEntity.status(201).body(toFabricNetwork(entity));
  }

  private static final ObjectMapper CONFIG_MAPPER = new ObjectMapper();

  /**
   * Serialize the OpenAPI {@code config} object to the JSONB string stored on the entity. The
   * generated model carries it as a generic object (map); strings pass through unchanged.
   */
  static String toConfigJson(Object config) {
    if (config == null) {
      return null;
    }
    if (config instanceof String s) {
      return s.isBlank() ? null : s;
    }
    try {
      return CONFIG_MAPPER.writeValueAsString(config);
    } catch (Exception e) {
      throw new FabricNetworkValidationException(
          "config", "fabric config could not be serialized to JSON");
    }
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<FabricNetwork> getFabricNetwork(UUID datacenterId, UUID fabricNetworkId) {
    return ResponseEntity.ok(toFabricNetwork(fabricNetworksService.getById(fabricNetworkId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.FABRIC_NETWORK_MANAGE)
  public ResponseEntity<Void> deleteFabricNetwork(UUID datacenterId, UUID fabricNetworkId) {
    fabricNetworksService.delete(datacenterId, fabricNetworkId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.FABRIC_NETWORK_MANAGE)
  public ResponseEntity<FabricNetwork> provisionFabricNetwork(
      UUID datacenterId, UUID fabricNetworkId) {
    return ResponseEntity.accepted()
        .body(toFabricNetwork(fabricNetworksService.provisionAgain(datacenterId, fabricNetworkId)));
  }

  // ── Public IP pools ──────────────────────────────────────────────────────

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<List<PublicIpPool>> listPublicIpPools(UUID datacenterId) {
    return ResponseEntity.ok(
        publicIpPoolsService.listByDatacenter(datacenterId).stream()
            .map(this::toPublicIpPool)
            .toList());
  }

  @Override
  @RequiresPermission(Permission.Actions.PUBLIC_IP_POOL_MANAGE)
  public ResponseEntity<PublicIpPool> createPublicIpPool(
      UUID datacenterId, PublicIpPoolCreate create) {
    PublicIpPoolEntity entity =
        publicIpPoolsService.create(
            datacenterId, create.getCidr(), create.getName(), create.getDescription());
    return ResponseEntity.status(201).body(toPublicIpPool(entity));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<PublicIpPool> getPublicIpPool(UUID datacenterId, UUID poolId) {
    return ResponseEntity.ok(toPublicIpPool(publicIpPoolsService.getById(poolId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.PUBLIC_IP_POOL_MANAGE)
  public ResponseEntity<Void> deletePublicIpPool(UUID datacenterId, UUID poolId) {
    publicIpPoolsService.delete(poolId);
    return ResponseEntity.noContent().build();
  }

  // ── Network edge nodes ───────────────────────────────────────────────────

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<List<NetworkEdgeNode>> listNetworkEdgeNodes(UUID datacenterId) {
    return ResponseEntity.ok(
        edgeNodesService.listByDatacenter(datacenterId).stream()
            .map(this::toNetworkEdgeNode)
            .toList());
  }

  @Override
  @RequiresPermission(Permission.Actions.NETWORK_EDGE_NODE_MANAGE)
  public ResponseEntity<NetworkEdgeNode> createNetworkEdgeNode(
      UUID datacenterId, NetworkEdgeNodeCreate create) {
    NetworkEdgeNodeEntity entity =
        edgeNodesService.register(
            datacenterId,
            create.getName(),
            create.getHost(),
            NetworkEdgeNodeEntity.NetworkEdgeNodeType.valueOf(create.getType().name()),
            toCapabilitiesJson(create.getCapabilities()));
    return ResponseEntity.status(201).body(toNetworkEdgeNode(entity));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<NetworkEdgeNode> getNetworkEdgeNode(UUID datacenterId, UUID nodeId) {
    return ResponseEntity.ok(toNetworkEdgeNode(edgeNodesService.getById(nodeId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.NETWORK_EDGE_NODE_MANAGE)
  public ResponseEntity<NetworkEdgeNode> updateNetworkEdgeNode(
      UUID datacenterId, UUID nodeId, NetworkEdgeNodeCreate create) {
    NetworkEdgeNodeEntity.NetworkEdgeNodeType type =
        create.getType() != null
            ? NetworkEdgeNodeEntity.NetworkEdgeNodeType.valueOf(create.getType().name())
            : null;
    NetworkEdgeNodeEntity entity =
        edgeNodesService.update(
            nodeId,
            create.getName(),
            create.getHost(),
            type,
            toCapabilitiesJson(create.getCapabilities()));
    return ResponseEntity.ok(toNetworkEdgeNode(entity));
  }

  @Override
  @RequiresPermission(Permission.Actions.NETWORK_EDGE_NODE_MANAGE)
  public ResponseEntity<Void> deleteNetworkEdgeNode(UUID datacenterId, UUID nodeId) {
    edgeNodesService.deactivate(nodeId);
    return ResponseEntity.noContent().build();
  }

  // ── Network capabilities ─────────────────────────────────────────────────

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_READ)
  public ResponseEntity<DatacenterNetworkCapabilities> getDatacenterNetworkCapabilities(
      UUID datacenterId) {
    return ResponseEntity.ok(toCapabilities(capabilitiesService.getByDatacenterId(datacenterId)));
  }

  @Override
  @RequiresPermission(Permission.Actions.DATACENTER_NETWORK_CAPABILITIES_MANAGE)
  public ResponseEntity<DatacenterNetworkCapabilities> updateDatacenterNetworkCapabilities(
      UUID datacenterId, DatacenterNetworkCapabilities body) {
    DatacenterNetworkCapabilitiesEntity entity =
        capabilitiesService.update(
            datacenterId,
            body.getPublicIpSupported(),
            body.getVpnSupported(),
            body.getBgpSupported(),
            body.getHaGatewaySupported(),
            body.getVxlanSupported(),
            body.getMultiRegionSupported(),
            body.getL7LbSupported(),
            body.getIpv6Supported(),
            body.getDualStackSupported());
    return ResponseEntity.ok(toCapabilities(entity));
  }

  // ── Mappers ──────────────────────────────────────────────────────────────

  private FabricNetwork toFabricNetwork(FabricNetworkEntity entity) {
    FabricNetwork api = new FabricNetwork();
    api.setId(entity.getId());
    if (entity.getNodeCluster() != null) {
      api.setNodeClusterId(entity.getNodeCluster().getId());
    }
    api.setName(entity.getName());
    if (entity.getType() != null) {
      api.setType(FabricNetworkType.fromValue(entity.getType().name()));
    }
    if (entity.getRole() != null) {
      api.setRole(FabricNetworkRole.fromValue(entity.getRole().name()));
    }
    api.setExternalId(entity.getExternalId());
    api.setVlanId(entity.getVlanId());
    if (entity.getStatus() != null) {
      api.setStatus(FabricNetwork.StatusEnum.fromValue(entity.getStatus().name()));
    }
    api.setManageZone(entity.isManagedZone());
    api.setState(stateOf(entity));
    api.setLastError(entity.getLastError());
    api.setMtu(entity.getZoneMtu());
    if (entity.getZonePeers() != null) {
      api.setPeers(
          entity.getZonePeers().entrySet().stream()
              .sorted(Map.Entry.comparingByKey())
              .map(peer -> new FabricNetworkPeer(peer.getKey(), peer.getValue()))
              .toList());
    }
    api.setCreatedAt(toOffset(entity.getCreatedAt()));
    api.setUpdatedAt(toOffset(entity.getUpdatedAt()));
    return api;
  }

  static FabricNetwork.StateEnum stateOf(FabricNetworkEntity entity) {
    if (entity.isDeleting()) {
      return FabricNetwork.StateEnum.DELETING;
    }
    if (entity.getStatus() == FabricNetworkEntity.FabricNetworkStatus.ACTIVE) {
      return FabricNetwork.StateEnum.READY;
    }
    return entity.isManagedZone() && entity.getLastError() == null
        ? FabricNetwork.StateEnum.CREATING
        : FabricNetwork.StateEnum.ERROR;
  }

  private PublicIpPool toPublicIpPool(PublicIpPoolEntity entity) {
    PublicIpPool api = new PublicIpPool();
    api.setId(entity.getId());
    if (entity.getDatacenter() != null) {
      api.setDatacenterId(entity.getDatacenter().getId());
    }
    api.setCidr(entity.getCidr());
    api.setName(entity.getName());
    api.setDescription(entity.getDescription());
    api.setTotalIps(entity.getTotalIps());
    api.setAllocatedIps(entity.getAllocatedIps());
    api.setAvailableIps(entity.getAvailableIps());
    if (entity.getStatus() != null) {
      api.setStatus(PublicIpPool.StatusEnum.fromValue(entity.getStatus()));
    }
    api.setCreatedAt(toOffset(entity.getCreatedAt()));
    return api;
  }

  /** An empty object means that the caller sent none, because the generated model starts empty. */
  static String toCapabilitiesJson(Map<String, Object> capabilities) {
    return capabilities == null || capabilities.isEmpty()
        ? null
        : CONFIG_MAPPER.writeValueAsString(capabilities);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> fromCapabilitiesJson(String json) {
    return json == null ? null : CONFIG_MAPPER.readValue(json, Map.class);
  }

  private NetworkEdgeNode toNetworkEdgeNode(NetworkEdgeNodeEntity entity) {
    NetworkEdgeNode api = new NetworkEdgeNode();
    api.setId(entity.getId());
    if (entity.getDatacenter() != null) {
      api.setDatacenterId(entity.getDatacenter().getId());
    }
    api.setName(entity.getName());
    api.setHost(entity.getHost());
    if (entity.getType() != null) {
      api.setType(NetworkEdgeNodeType.fromValue(entity.getType().name()));
    }
    if (entity.getStatus() != null) {
      api.setStatus(NetworkEdgeNodeStatus.fromValue(entity.getStatus().name()));
    }
    api.setCapabilities(fromCapabilitiesJson(entity.getCapabilities()));
    api.setCreatedAt(toOffset(entity.getCreatedAt()));
    api.setUpdatedAt(toOffset(entity.getUpdatedAt()));
    return api;
  }

  private DatacenterNetworkCapabilities toCapabilities(DatacenterNetworkCapabilitiesEntity entity) {
    DatacenterNetworkCapabilities api = new DatacenterNetworkCapabilities();
    if (entity.getDatacenter() != null) {
      api.setDatacenterId(entity.getDatacenter().getId());
    }
    api.setPublicIpSupported(entity.isPublicIpSupported());
    api.setVpnSupported(entity.isVpnSupported());
    api.setBgpSupported(entity.isBgpSupported());
    api.setHaGatewaySupported(entity.isHaGatewaySupported());
    api.setVxlanSupported(entity.isVxlanSupported());
    api.setMultiRegionSupported(entity.isMultiRegionSupported());
    api.setL7LbSupported(entity.isL7LbSupported());
    api.setIpv6Supported(entity.isIpv6Supported());
    api.setDualStackSupported(entity.isDualStackSupported());
    api.setUpdatedAt(toOffset(entity.getUpdatedAt()));
    return api;
  }

  private static OffsetDateTime toOffset(java.time.Instant instant) {
    return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
  }
}
