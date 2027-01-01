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
import com.yorel.muxon.api.model.DatacenterFeature;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.EntityReference;
import com.yorel.muxon.api.model.GetTenantDatacenterEffective200Response;
import com.yorel.muxon.api.model.GrantGuarantee;
import com.yorel.muxon.api.model.ResourceLimits;
import com.yorel.muxon.api.model.StorageUsage;
import com.yorel.muxon.api.model.TenantDatacenterGrant;
import com.yorel.muxon.api.model.TenantDatacenterGrantCreate;
import com.yorel.muxon.api.model.TenantDatacenterGrantList;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.placement.GrantShare;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import com.yorel.muxon.services.capacity.DatacenterCapacityService;
import com.yorel.muxon.services.placement.VmPlacement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class TenantDatacenterGrantService {

  @Autowired private TenantDatacenterGrantRepository grantRepository;

  @Autowired private TenantRepository tenantRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private DatacentersService datacentersService;

  @Autowired
  private com.yorel.muxon.services.storage.StorageClassValidationService
      storageClassValidationService;

  @Autowired private TenantQuotaService tenantQuotaService;

  @Autowired private NodeRepository nodeRepository;

  @Autowired private GrantRemovalService grantRemovalService;

  @Autowired private ObjectMapper objectMapper;

  @Autowired private DatacenterCapacityService capacity;

  @Autowired private PlatformTransactionManager transactionManager;

  /** Changes the limits of a tenant, unless what is guaranteed to it then exceeds the servers. */
  private TenantDatacenterGrant change(
      UUID tenantId, UUID datacenterId, Supplier<TenantDatacenterGrant> change) {
    return new TransactionTemplate(transactionManager)
        .execute(
            status -> {
              grantRepository
                  .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
                  .ifPresent(grant -> tenantQuotaService.lockGrant(grant.getId()));
              return capacity.change(datacenterId, change);
            });
  }

  public TenantDatacenterGrant createTenantDatacenterGrant(
      UUID tenantId, TenantDatacenterGrantCreate create) {
    return change(
        tenantId, create.getDatacenterId(), () -> doCreateTenantDatacenterGrant(tenantId, create));
  }

  private TenantDatacenterGrant doCreateTenantDatacenterGrant(
      UUID tenantId, TenantDatacenterGrantCreate create) {
    TenantEntity tenant =
        tenantRepository
            .findById(tenantId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant not found: " + tenantId));
    DatacenterEntity datacenter =
        datacenterRepository
            .findById(create.getDatacenterId())
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Datacenter not found: " + create.getDatacenterId()));

    Optional<TenantDatacenterGrantEntity> existing =
        grantRepository.findByTenant_IdAndDatacenter_Id(tenantId, create.getDatacenterId());
    TenantDatacenterGrantEntity entity;
    if (existing.isPresent()) {
      entity = existing.get();
      applyCreateToEntity(create, entity);
      entity.setUpdatedAt(Instant.now());
    } else {
      entity = new TenantDatacenterGrantEntity();
      entity.setId(UUID.randomUUID());
      entity.setTenant(tenant);
      entity.setDatacenter(datacenter);
      applyCreateToEntity(create, entity);
      Instant now = Instant.now();
      entity.setCreatedAt(now);
      entity.setUpdatedAt(now);
    }
    TenantDatacenterGrantEntity saved = grantRepository.save(entity);
    return mapEntityToGrant(saved);
  }

  public TenantDatacenterGrantList listTenantDatacenters(
      UUID tenantId, Integer page, Integer perPage) {
    if (!tenantRepository.existsById(tenantId)) {
      throw new EntityNotFoundException("Tenant not found: " + tenantId);
    }
    int p = page != null ? Math.max(1, page) : 1;
    int pp = perPage != null ? Math.min(Math.max(1, perPage), 200) : 20;
    Pageable pageable = PageRequest.of(p - 1, pp);
    Page<TenantDatacenterGrantEntity> entityPage =
        grantRepository.findByTenant_Id(tenantId, pageable);
    List<TenantDatacenterGrant> items =
        entityPage.getContent().stream().map(this::mapEntityToGrant).toList();

    TenantDatacenterGrantList list = new TenantDatacenterGrantList();
    list.setTotal((int) entityPage.getTotalElements());
    list.setPage(p);
    list.setPerPage(pp);
    list.setItems(items);
    return list;
  }

  public TenantDatacenterGrant getTenantDatacenterGrant(UUID tenantId, UUID datacenterId) {
    TenantDatacenterGrantEntity entity =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Tenant datacenter grant not found for tenant "
                            + tenantId
                            + " and datacenter "
                            + datacenterId));
    return mapEntityToGrant(entity);
  }

  public TenantDatacenterGrant replaceTenantDatacenterGrant(
      UUID tenantId, UUID datacenterId, TenantDatacenterGrant grant) {
    return change(
        tenantId,
        datacenterId,
        () -> doReplaceTenantDatacenterGrant(tenantId, datacenterId, grant));
  }

  private TenantDatacenterGrant doReplaceTenantDatacenterGrant(
      UUID tenantId, UUID datacenterId, TenantDatacenterGrant grant) {
    TenantDatacenterGrantEntity entity =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Tenant datacenter grant not found for tenant "
                            + tenantId
                            + " and datacenter "
                            + datacenterId));
    applyGrantToEntity(grant, entity);
    entity.setUpdatedAt(Instant.now());
    TenantDatacenterGrantEntity saved = grantRepository.save(entity);
    return mapEntityToGrant(saved);
  }

  public TenantDatacenterGrant updateTenantDatacenterGrant(
      UUID tenantId, UUID datacenterId, TenantDatacenterGrant grant) {
    return change(
        tenantId, datacenterId, () -> doUpdateTenantDatacenterGrant(tenantId, datacenterId, grant));
  }

  private TenantDatacenterGrant doUpdateTenantDatacenterGrant(
      UUID tenantId, UUID datacenterId, TenantDatacenterGrant grant) {
    TenantDatacenterGrantEntity entity =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Tenant datacenter grant not found for tenant "
                            + tenantId
                            + " and datacenter "
                            + datacenterId));
    if (grant.getAccess() != null) entity.setAccess(grant.getAccess());
    if (grant.getLimits() != null) entity.setLimits(toMap(grant.getLimits()));
    if (grant.getEnabledFeatures() != null) {
      entity.setEnabledFeatures(stringsFromFeatures(grant.getEnabledFeatures()));
    }
    if (grant.getOverrideSettings() != null) {
      entity.setOverrideSettings(grant.getOverrideSettings());
    }
    entity.setUpdatedAt(Instant.now());
    TenantDatacenterGrantEntity saved = grantRepository.save(entity);
    return mapEntityToGrant(saved);
  }

  @Transactional
  public void deleteTenantDatacenterGrant(UUID tenantId, UUID datacenterId) {
    TenantDatacenterGrantEntity entity =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Tenant datacenter grant not found for tenant "
                            + tenantId
                            + " and datacenter "
                            + datacenterId));
    grantRemovalService.remove(entity.getId());
  }

  public GetTenantDatacenterEffective200Response getTenantDatacenterEffective(
      UUID tenantId, UUID datacenterId) {
    TenantDatacenterGrantEntity grantEntity =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Tenant datacenter grant not found for tenant "
                            + tenantId
                            + " and datacenter "
                            + datacenterId));
    DatacenterEntity dcEntity =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () -> new EntityNotFoundException("Datacenter not found: " + datacenterId));

    Datacenter datacenter = datacentersService.getDatacenterForTenant(datacenterId);
    TenantDatacenterGrant grant = mapEntityToGrant(grantEntity);
    DatacenterSettings effectiveSettings =
        mergeEffectiveSettings(dcEntity.getSettings(), grantEntity.getOverrideSettings());

    GetTenantDatacenterEffective200Response response =
        new GetTenantDatacenterEffective200Response();
    response.setDatacenter(datacenter);
    response.setGrant(grant);
    response.setEffectiveSettings(effectiveSettings);
    return response;
  }

  private void applyCreateToEntity(
      TenantDatacenterGrantCreate create, TenantDatacenterGrantEntity entity) {
    entity.setAccess(create.getAccess() != null ? create.getAccess() : true);
    entity.setLimits(toMap(create.getLimits()));
    entity.setEnabledFeatures(
        create.getEnabledFeatures() != null
            ? stringsFromFeatures(create.getEnabledFeatures())
            : null);
    entity.setOverrideSettings(create.getOverrideSettings());
  }

  private void applyGrantToEntity(TenantDatacenterGrant grant, TenantDatacenterGrantEntity entity) {
    entity.setAccess(grant.getAccess() != null ? grant.getAccess() : true);
    entity.setLimits(toMap(grant.getLimits()));
    entity.setEnabledFeatures(
        grant.getEnabledFeatures() != null
            ? stringsFromFeatures(grant.getEnabledFeatures())
            : null);
    entity.setOverrideSettings(grant.getOverrideSettings());
  }

  private static List<String> stringsFromFeatures(List<DatacenterFeature> features) {
    if (features == null) return null;
    return features.stream().map(DatacenterFeature::getValue).collect(Collectors.toList());
  }

  private static List<DatacenterFeature> featuresFromStrings(List<String> strings) {
    if (strings == null || strings.isEmpty()) return new ArrayList<>();
    List<DatacenterFeature> result = new ArrayList<>();
    for (String s : strings) {
      try {
        result.add(DatacenterFeature.fromValue(s));
      } catch (IllegalArgumentException ignored) {
        // skip unknown feature values
      }
    }
    return result;
  }

  private TenantDatacenterGrant mapEntityToGrant(TenantDatacenterGrantEntity entity) {
    TenantDatacenterGrant grant = new TenantDatacenterGrant();
    grant.setId(entity.getId());
    TenantEntity tenant = entity.getTenant();
    EntityReference tenantRef = new EntityReference();
    tenantRef.setId(tenant.getId());
    tenantRef.setName(tenant.getName());
    tenantRef.setDescription(tenant.getDisplayName());
    grant.setTenant(tenantRef);
    DatacenterEntity dc = entity.getDatacenter();
    EntityReference datacenterRef = new EntityReference();
    datacenterRef.setId(dc.getId());
    datacenterRef.setName(dc.getName());
    datacenterRef.setDescription(dc.getDescription());
    grant.setDatacenter(datacenterRef);
    grant.setAccess(entity.getAccess() != null ? entity.getAccess() : true);
    grant.setLimits(fromMap(entity.getLimits()));
    grant.setEnabledFeatures(featuresFromStrings(entity.getEnabledFeatures()));
    grant.setOverrideSettings(entity.getOverrideSettings());
    grant.setGuarantee(guarantee(entity));
    grant.setPlacementGroupsAvailable(
        nodeRepository.countByDatacenter(dc.getId()) >= VmPlacement.MIN_NODES_FOR_GROUPS);
    if (entity.getCreatedAt() != null) {
      grant.setCreatedAt(entity.getCreatedAt().atOffset(ZoneOffset.UTC));
    }
    if (entity.getUpdatedAt() != null) {
      grant.setUpdatedAt(entity.getUpdatedAt().atOffset(ZoneOffset.UTC));
    }
    return grant;
  }

  private GrantGuarantee guarantee(TenantDatacenterGrantEntity entity) {
    GrantShare share = TenantQuotaService.shareOf(entity);
    if (share.cpuPercent() == 0 && share.memoryPercent() == 0) {
      return null;
    }
    Guarantee amount = share.amount();
    Guarantee used = tenantQuotaService.guaranteesUsed(share);
    return new GrantGuarantee()
        .cpuPercent(share.cpuPercent())
        .memoryPercent(share.memoryPercent())
        .cpus(amount.cpus())
        .memoryMb(amount.memoryMb())
        .usedCpus(used.cpus())
        .usedMemoryMb(used.memoryMb());
  }

  private static DatacenterSettings mergeEffectiveSettings(
      DatacenterSettings base, DatacenterSettings override) {
    DatacenterSettings result = base != null ? base : new DatacenterSettings();
    if (override == null) return result;
    if (override.getVmClasses() != null) result.setVmClasses(override.getVmClasses());
    if (override.getStorageClasses() != null) {
      result.setStorageClasses(override.getStorageClasses());
    }
    if (override.getNetworkDomains() != null) {
      result.setNetworkDomains(override.getNetworkDomains());
    }
    if (override.getProviderSpecificSettings() != null) {
      result.setProviderSpecificSettings(override.getProviderSpecificSettings());
    }
    return result;
  }

  public List<String> getEffectiveStorageClasses(UUID tenantId, UUID datacenterId) {
    return storageClassValidationService.getEffectiveStorageClasses(tenantId, datacenterId);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> toMap(Object value) {
    if (value == null) {
      return null;
    }
    return objectMapper.convertValue(value, Map.class);
  }

  private ResourceLimits fromMap(Map<String, Object> value) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    try {
      return objectMapper.convertValue(value, ResourceLimits.class);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(
          "Failed to deserialize tenant datacenter grant limits JSON", e);
    }
  }

  public java.util.Map<String, StorageUsage> getStorageUsageByClass(
      UUID tenantId, UUID datacenterId) {
    java.util.Map<String, Long> limits =
        storageClassValidationService.getStorageClassLimits(tenantId, datacenterId);
    java.util.Map<String, StorageUsage> result = new java.util.HashMap<>();
    if (limits.isEmpty()) {
      return result;
    }
    UUID grantId =
        grantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"))
            .getId();
    Map<String, Long> usedMbByClass = tenantQuotaService.getUsage(grantId).storageMbByClass();

    for (java.util.Map.Entry<String, Long> entry : limits.entrySet()) {
      long limitGb = entry.getValue();
      double usedGb = usedMbByClass.getOrDefault(entry.getKey(), 0L) / 1024.0;
      StorageUsage usage = new StorageUsage();
      usage.setStorageClass(entry.getKey());
      usage.setUsedGb((long) Math.ceil(usedGb));
      usage.setLimitGb(limitGb);
      usage.setUtilizationPercent(limitGb > 0 ? usedGb * 100.0 / limitGb : 0.0);
      result.put(entry.getKey(), usage);
    }

    return result;
  }
}
