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

import com.yorel.muxon.api.model.Datacenter;
import com.yorel.muxon.api.model.DatacenterCapacity;
import com.yorel.muxon.api.model.DatacenterCreate;
import com.yorel.muxon.api.model.DatacenterList;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DatacenterUpdate;
import com.yorel.muxon.api.model.DatacenterUsage;
import com.yorel.muxon.api.model.EntityReference;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.StorageClassValidationResult;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.NetworkEdgeNodeRepository;
import com.yorel.muxon.db.repository.NodeClusterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.capacity.DatacenterCapacityService;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

@Service
public class DatacentersService {

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private NodeClusterRepository nodeClusterRepository;

  @Autowired private ProviderRepository providerRepository;

  @Autowired private NodeRepository nodeRepository;

  @Autowired private TenantDatacenterGrantRepository grantRepository;

  @Autowired private GrantRemovalService grantRemovalService;

  @Autowired private SubnetRepository subnetRepository;

  @Autowired private FloatingIpRepository floatingIpRepository;

  @Autowired private NetworkEdgeNodeRepository networkEdgeNodeRepository;

  /** Must be longer than the orchestrator's {@code muxon.provider.usage-refresh-interval-ms}. */
  @Value("${muxon.provider.usage-stale-after:5m}")
  private Duration usageStaleAfter;

  @Autowired
  private com.yorel.muxon.services.storage.StorageClassValidationService
      storageClassValidationService;

  @Autowired private DefaultStorageClassService defaultStorageClasses;

  @Autowired(required = false)
  private DatacenterNetworkCapabilitiesService datacenterNetworkCapabilitiesService;

  @Autowired(required = false)
  private com.yorel.muxon.db.repository.FabricNetworkRepository fabricNetworkRepository;

  @Autowired(required = false)
  private com.yorel.muxon.db.repository.PublicIpPoolRepository publicIpPoolRepository;

  @Autowired(required = false)
  private com.yorel.muxon.db.repository.DatacenterNetworkCapabilitiesRepository
      dcNetworkCapabilitiesRepository;

  @Autowired private DatacenterCapacityService capacity;

  /** Create a new datacenter. Provider type is derived from the node cluster's provider. */
  public Datacenter createDatacenter(DatacenterCreate datacenterCreate) {
    // Validate datacenter name is unique
    if (datacenterRepository.existsByName(datacenterCreate.getName())) {
      throw new RuntimeException(
          "DATACENTER_ALREADY_EXISTS: Datacenter with name '"
              + datacenterCreate.getName()
              + "' already exists");
    }

    // Validate node cluster exists
    NodeClusterEntity nodeCluster =
        nodeClusterRepository
            .findById(datacenterCreate.getNodeClusterId())
            .orElseThrow(
                () ->
                    new RuntimeException(
                        "NODE_CLUSTER_NOT_FOUND: Node cluster with ID "
                            + datacenterCreate.getNodeClusterId()
                            + " not found"));

    // Check node cluster is not already linked to another datacenter
    datacenterRepository
        .findByNodeClusterId(datacenterCreate.getNodeClusterId())
        .ifPresent(
            dc -> {
              throw new RuntimeException(
                  "NODE_CLUSTER_ALREADY_LINKED: Node cluster is already linked to datacenter "
                      + dc.getId());
            });

    // Get provider to derive provider type
    ProviderEntity provider =
        providerRepository
            .findById(nodeCluster.getProvider().getId())
            .orElseThrow(
                () ->
                    new RuntimeException(
                        "PROVIDER_NOT_FOUND: Provider with ID "
                            + nodeCluster.getProvider().getId()
                            + " not found"));

    // Create datacenter entity
    DatacenterEntity entity = new DatacenterEntity();
    entity.setId(UUID.randomUUID());
    entity.setName(datacenterCreate.getName());
    entity.setDescription(datacenterCreate.getDescription());
    entity.setNodeCluster(nodeCluster);

    entity.setCapacity(DatacenterLiveStatus.capacity(datacenterCreate.getCapacity(), null));

    // Set settings with derived provider type
    DatacenterSettings settings = datacenterCreate.getSettings();
    if (settings == null) {
      settings = new DatacenterSettings();
    }
    // Derive provider type from provider
    settings.setProviderType(provider.getType());
    defaultStorageClasses.check(settings, provider.getType());
    entity.setMemoryRatio(BigDecimal.ONE);
    applySettings(entity, settings);

    Instant now = Instant.now();
    entity.setCreatedAt(now);
    entity.setUpdatedAt(now);

    DatacenterEntity saved = datacenterRepository.save(entity);

    // Auto-create default network capabilities record
    if (datacenterNetworkCapabilitiesService != null) {
      datacenterNetworkCapabilitiesService.createDefaults(saved);
    }

    return mapEntityToApi(saved);
  }

  /** Deletes a datacenter and the tenants' access to it, unless something in it is in use. */
  @Transactional
  public void deleteDatacenter(UUID datacenterId) {
    DatacenterEntity datacenter =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () -> new EntityNotFoundException("Datacenter not found: " + datacenterId));
    grantRepository
        .findByDatacenter_Id(datacenterId)
        .forEach(grant -> grantRemovalService.remove(grant.getId()));

    List<String> inUse = new ArrayList<>();
    if (subnetRepository.existsByDatacenterId(datacenterId)) {
      inUse.add("subnets");
    }
    if (floatingIpRepository.existsByDatacenterId(datacenterId)) {
      inUse.add("floating IPs");
    }
    if (publicIpPoolRepository.existsByDatacenterId(datacenterId)) {
      inUse.add("public IP pools");
    }
    if (networkEdgeNodeRepository.existsByDatacenterId(datacenterId)) {
      inUse.add("edge nodes");
    }
    if (!inUse.isEmpty()) {
      throw new IllegalStateException(
          String.format(
              "Datacenter %s still has %s. Delete them first.",
              datacenter.getName(), String.join(", ", inUse)));
    }
    datacenterRepository.delete(datacenter);
  }

  public Datacenter getDatacenter(UUID datacenterId) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));
    return mapEntityToApi(entity);
  }

  public DatacenterSettings getDatacenterSettings(UUID datacenterId) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));
    return settingsOf(entity);
  }

  /** List datacenters with optional filtering by provider type. */
  public DatacenterList listDatacenters(Integer page, Integer perPage, ProviderType providerType) {
    Pageable pageable = PageRequest.of(page - 1, perPage);
    Page<DatacenterEntity> entityPage;

    if (providerType != null) {
      // Filter by provider type
      List<DatacenterEntity> filtered = datacenterRepository.findByProviderType(providerType);
      // Apply pagination manually for filtered results
      int start = (page - 1) * perPage;
      int end = Math.min(start + perPage, filtered.size());
      List<DatacenterEntity> pageContent =
          start < filtered.size() ? filtered.subList(start, end) : new ArrayList<>();
      entityPage =
          new org.springframework.data.domain.PageImpl<>(pageContent, pageable, filtered.size());
    } else {
      entityPage = datacenterRepository.findAll(pageable);
    }

    List<Datacenter> apiDatacenters = mapEntitiesToApi(entityPage.getContent());

    DatacenterList datacenterList = new DatacenterList();
    datacenterList.setTotal((int) entityPage.getTotalElements());
    datacenterList.setPage(page);
    datacenterList.setPerPage(perPage);
    datacenterList.setItems(apiDatacenters);
    return datacenterList;
  }

  /**
   * Takes over settings. What the servers may give out is kept in columns of its own, and stays as
   * it is when it is left out.
   */
  private static void applySettings(DatacenterEntity entity, DatacenterSettings settings) {
    Boolean overcommit = settings.getMemoryOvercommitAllowed();
    if (Boolean.FALSE.equals(overcommit)) {
      entity.setMemoryRatio(BigDecimal.ONE);
    } else if (Boolean.TRUE.equals(overcommit) && !overcommitAllowed(entity)) {
      entity.setMemoryRatio(null);
    }
    Long hostMemoryMb = settings.getHostMemoryMb();
    if (hostMemoryMb != null) {
      entity.setHostMemoryMb(hostMemoryMb == 0 ? null : hostMemoryMb);
    }
    entity.setSettings(copy(settings));
  }

  private static boolean overcommitAllowed(DatacenterEntity entity) {
    return entity.getMemoryRatio() == null || entity.getMemoryRatio().compareTo(BigDecimal.ONE) > 0;
  }

  private static DatacenterSettings settingsOf(DatacenterEntity entity) {
    return copy(entity.getSettings() == null ? new DatacenterSettings() : entity.getSettings())
        .memoryOvercommitAllowed(overcommitAllowed(entity))
        .hostMemoryMb(entity.getHostMemoryMb());
  }

  /** Without what has a column. */
  private static DatacenterSettings copy(DatacenterSettings settings) {
    return new DatacenterSettings()
        .providerType(settings.getProviderType())
        .vmClasses(settings.getVmClasses())
        .storageClasses(settings.getStorageClasses())
        .defaultStorageClass(settings.getDefaultStorageClass())
        .networkDomains(settings.getNetworkDomains())
        .providerSpecificSettings(settings.getProviderSpecificSettings());
  }

  /** Replace datacenter (full update). Note: nodeClusterId cannot be modified after creation. */
  @Transactional
  public Datacenter replaceDatacenter(UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    return capacity.change(datacenterId, () -> doReplaceDatacenter(datacenterId, datacenterUpdate));
  }

  private Datacenter doReplaceDatacenter(UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));

    if (datacenterUpdate.getSettings() != null) {
      checkDefaultStorageClass(entity, datacenterUpdate.getSettings());
    }

    entity.setName(datacenterUpdate.getName());
    entity.setDescription(datacenterUpdate.getDescription());

    // Update capacity if provided
    if (datacenterUpdate.getCapacity() != null) {
      entity.setCapacity(DatacenterLiveStatus.capacity(datacenterUpdate.getCapacity(), null));
    }

    // Update settings if provided (but provider type is read-only)
    if (datacenterUpdate.getSettings() != null) {
      DatacenterSettings currentSettings = entity.getSettings();
      DatacenterSettings newSettings = datacenterUpdate.getSettings();

      // Preserve provider type (cannot be modified)
      newSettings.setProviderType(currentSettings.getProviderType());
      applySettings(entity, newSettings);
    }

    entity.setUpdatedAt(Instant.now());
    DatacenterEntity saved = datacenterRepository.save(entity);
    return mapEntityToApi(saved);
  }

  /** Update datacenter (partial update). */
  @Transactional
  public Datacenter updateDatacenter(UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    return capacity.change(datacenterId, () -> doUpdateDatacenter(datacenterId, datacenterUpdate));
  }

  private Datacenter doUpdateDatacenter(UUID datacenterId, DatacenterUpdate datacenterUpdate) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));

    if (datacenterUpdate.getSettings() != null) {
      DatacenterSettings settings = datacenterUpdate.getSettings();
      if (settings.getDefaultStorageClass() == null && entity.getSettings() != null) {
        settings.setDefaultStorageClass(entity.getSettings().getDefaultStorageClass());
      }
      checkDefaultStorageClass(entity, settings);
    }

    if (datacenterUpdate.getName() != null) {
      entity.setName(datacenterUpdate.getName());
    }
    if (datacenterUpdate.getDescription() != null) {
      entity.setDescription(datacenterUpdate.getDescription());
    }

    // Update capacity if provided
    if (datacenterUpdate.getCapacity() != null) {
      entity.setCapacity(DatacenterLiveStatus.capacity(datacenterUpdate.getCapacity(), null));
    }

    // Update settings if provided (but provider type is read-only)
    if (datacenterUpdate.getSettings() != null) {
      DatacenterSettings currentSettings = entity.getSettings();
      DatacenterSettings newSettings = datacenterUpdate.getSettings();

      // Preserve provider type (cannot be modified)
      if (currentSettings != null) {
        newSettings.setProviderType(currentSettings.getProviderType());
      }
      applySettings(entity, newSettings);
    }

    entity.setUpdatedAt(Instant.now());
    DatacenterEntity saved = datacenterRepository.save(entity);
    return mapEntityToApi(saved);
  }

  /** Replace datacenter settings. Note: providerType is read-only and cannot be modified. */
  @Transactional
  public DatacenterSettings replaceDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    return capacity.change(
        datacenterId, () -> doReplaceDatacenterSettings(datacenterId, datacenterSettings));
  }

  private DatacenterSettings doReplaceDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));

    checkDefaultStorageClass(entity, datacenterSettings);
    DatacenterSettings currentSettings = entity.getSettings();
    // Preserve provider type (cannot be modified)
    datacenterSettings.setProviderType(
        currentSettings != null ? currentSettings.getProviderType() : null);

    applySettings(entity, datacenterSettings);
    entity.setUpdatedAt(Instant.now());
    datacenterRepository.save(entity);
    return settingsOf(entity);
  }

  /**
   * Update datacenter settings (partial update). Note: providerType is read-only and cannot be
   * modified.
   */
  @Transactional
  public DatacenterSettings updateDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    return capacity.change(
        datacenterId, () -> doUpdateDatacenterSettings(datacenterId, datacenterSettings));
  }

  private DatacenterSettings doUpdateDatacenterSettings(
      UUID datacenterId, DatacenterSettings datacenterSettings) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));

    // A copy, so that refused settings are not saved with the entity.
    DatacenterSettings mergedSettings = new DatacenterSettings();
    DatacenterSettings currentSettings = entity.getSettings();
    if (currentSettings != null) {
      mergedSettings
          .providerType(currentSettings.getProviderType())
          .vmClasses(currentSettings.getVmClasses())
          .storageClasses(currentSettings.getStorageClasses())
          .defaultStorageClass(currentSettings.getDefaultStorageClass())
          .networkDomains(currentSettings.getNetworkDomains())
          .providerSpecificSettings(currentSettings.getProviderSpecificSettings());
    }

    // Merge settings (but preserve provider type). A list that the request leaves out arrives as an
    // empty one, so only PUT can empty a list.
    if (!CollectionUtils.isEmpty(datacenterSettings.getVmClasses())) {
      mergedSettings.setVmClasses(datacenterSettings.getVmClasses());
    }
    if (!CollectionUtils.isEmpty(datacenterSettings.getStorageClasses())) {
      mergedSettings.setStorageClasses(datacenterSettings.getStorageClasses());
    }
    if (!CollectionUtils.isEmpty(datacenterSettings.getNetworkDomains())) {
      mergedSettings.setNetworkDomains(datacenterSettings.getNetworkDomains());
    }
    if (!CollectionUtils.isEmpty(datacenterSettings.getProviderSpecificSettings())) {
      mergedSettings.setProviderSpecificSettings(datacenterSettings.getProviderSpecificSettings());
    }

    if (datacenterSettings.getDefaultStorageClass() != null) {
      mergedSettings.setDefaultStorageClass(datacenterSettings.getDefaultStorageClass());
    }
    checkDefaultStorageClass(entity, mergedSettings);
    mergedSettings.setMemoryOvercommitAllowed(datacenterSettings.getMemoryOvercommitAllowed());
    mergedSettings.setHostMemoryMb(datacenterSettings.getHostMemoryMb());
    applySettings(entity, mergedSettings);
    entity.setUpdatedAt(Instant.now());
    datacenterRepository.save(entity);
    return settingsOf(entity);
  }

  private void checkDefaultStorageClass(DatacenterEntity entity, DatacenterSettings settings) {
    defaultStorageClasses.check(settings, entity.getNodeCluster().getProvider().getType());
  }

  /** Update datacenter capacity. */
  public DatacenterCapacity updateDatacenterCapacity(
      UUID datacenterId, DatacenterCapacity capacity) {
    DatacenterEntity entity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter with ID " + datacenterId + " not found"));

    entity.setCapacity(DatacenterLiveStatus.capacity(capacity, null));
    entity.setUpdatedAt(Instant.now());
    DatacenterEntity saved = datacenterRepository.save(entity);
    return saved.getCapacity();
  }

  /** The datacenter without node health or measured usage, which tenants do not get to see. */
  public Datacenter getDatacenterForTenant(UUID datacenterId) {
    Datacenter datacenter = getDatacenter(datacenterId);
    datacenter.setHealth(null);
    datacenter.setUsage(null);
    if (datacenter.getSettings() != null) {
      datacenter.getSettings().setMemoryOvercommitAllowed(null);
      datacenter.getSettings().setHostMemoryMb(null);
    }
    datacenter.setCapacity(DatacenterLiveStatus.capacity(datacenter.getCapacity(), null));
    return datacenter;
  }

  private Datacenter mapEntityToApi(DatacenterEntity entity) {
    return mapEntitiesToApi(List.of(entity)).getFirst();
  }

  private List<Datacenter> mapEntitiesToApi(List<DatacenterEntity> entities) {
    List<UUID> clusterIds = entities.stream().map(dc -> dc.getNodeCluster().getId()).toList();
    Map<UUID, List<NodeEntity>> nodesByCluster =
        nodeRepository.findByCluster_IdIn(clusterIds).stream()
            .collect(Collectors.groupingBy(node -> node.getCluster().getId()));
    return entities.stream()
        .map(
            dc ->
                mapEntityToApi(
                    dc, nodesByCluster.getOrDefault(dc.getNodeCluster().getId(), List.of())))
        .toList();
  }

  private Datacenter mapEntityToApi(DatacenterEntity entity, List<NodeEntity> nodes) {
    Datacenter api = new Datacenter();
    api.setId(entity.getId());
    api.setName(entity.getName());
    api.setDescription(entity.getDescription());

    // Map node cluster
    EntityReference apiNodeCluster = new EntityReference();
    apiNodeCluster.setId(entity.getNodeCluster().getId());
    apiNodeCluster.setName(entity.getNodeCluster().getName());
    api.setNodeCluster(apiNodeCluster);

    // Map capacity, usage and health
    DatacenterUsage usage = DatacenterLiveStatus.usage(entity.getNodeCluster().getResources());
    api.setUsage(usage);
    api.setCapacity(DatacenterLiveStatus.capacity(entity.getCapacity(), usage));
    api.setHealth(DatacenterLiveStatus.health(nodes, Instant.now(), usageStaleAfter));

    // Map settings
    api.setSettings(settingsOf(entity));

    if (entity.getCreatedAt() != null) {
      api.setCreatedAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC));
    }
    if (entity.getUpdatedAt() != null) {
      api.setUpdatedAt(entity.getUpdatedAt().atOffset(ZoneOffset.UTC));
    }
    return api;
  }

  public List<String> getAvailableStorageClasses(UUID datacenterId) {
    return storageClassValidationService.getDatacenterStorageClasses(datacenterId);
  }

  public StorageClassValidationResult validateDatacenterStorageClasses(
      UUID datacenterId, List<String> storageClasses) {
    return storageClassValidationService.validateDatacenterStorageClasses(
        datacenterId, storageClasses);
  }
}
