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
package com.yorel.muxon.services.storage;

import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.StorageClassValidationResult;
import com.yorel.muxon.api.model.StorageClassWarning;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.StorageClassEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.StorageClassRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class StorageClassValidationService {

  @Autowired private StorageClassRepository storageClassRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private TenantDatacenterGrantRepository tenantDatacenterGrantRepository;

  public boolean storageClassExists(String storageClassName) {
    return storageClassRepository.findByName(storageClassName).isPresent();
  }

  public boolean isStorageClassAvailableInDatacenter(UUID datacenterId, String storageClassName) {
    DatacenterEntity datacenter = datacenterRepository.findById(datacenterId).orElse(null);
    if (datacenter == null || datacenter.getSettings() == null) {
      return false;
    }

    List<String> availableClasses = datacenter.getSettings().getStorageClasses();
    if (availableClasses == null || availableClasses.isEmpty()) {
      return true;
    }

    return availableClasses.contains(storageClassName);
  }

  public boolean isStorageClassAllowedForTenant(
      UUID tenantId, UUID datacenterId, String storageClassName) {
    List<String> effectiveClasses = getEffectiveStorageClasses(tenantId, datacenterId);
    return effectiveClasses.contains(storageClassName);
  }

  /**
   * Storage classes a tenant can use in a datacenter, by name.
   *
   * <p>These are the registered classes on both the datacenter's list and the grant's override
   * list. A missing or empty list does not restrict anything. A tenant without a grant can use
   * none.
   */
  public List<String> getEffectiveStorageClasses(UUID tenantId, UUID datacenterId) {
    DatacenterEntity datacenter = datacenterRepository.findById(datacenterId).orElse(null);
    TenantDatacenterGrantEntity grant =
        tenantDatacenterGrantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElse(null);
    if (datacenter == null || grant == null) {
      return Collections.emptyList();
    }

    return storageClassRepository.findAll().stream()
        .map(StorageClassEntity::getName)
        .filter(name -> isListed(datacenter.getSettings(), name))
        .filter(name -> isListed(grant.getOverrideSettings(), name))
        .sorted()
        .toList();
  }

  private static boolean isListed(DatacenterSettings settings, String storageClassName) {
    List<String> listed = settings != null ? settings.getStorageClasses() : null;
    return listed == null || listed.isEmpty() || listed.contains(storageClassName);
  }

  public Map<String, Long> getStorageClassLimits(UUID tenantId, UUID datacenterId) {
    TenantDatacenterGrantEntity grant =
        tenantDatacenterGrantRepository
            .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
            .orElse(null);

    if (grant == null || grant.getLimits() == null) {
      return Collections.emptyMap();
    }

    Object limitsGbObj = grant.getLimits().get("storageClassLimitsGb");
    if (!(limitsGbObj instanceof Map<?, ?> limitsGb)) {
      return Collections.emptyMap();
    }

    Map<String, Long> result = new HashMap<>();
    limitsGb.forEach(
        (key, value) -> {
          if (key instanceof String keyString && value instanceof Number numberValue) {
            result.put(keyString, numberValue.longValue());
          }
        });
    return result;
  }

  public StorageClassValidationResult validateStorageClasses(List<String> storageClasses) {
    StorageClassValidationResult result = new StorageClassValidationResult();
    List<StorageClassWarning> warnings = new ArrayList<>();
    boolean allValid = true;

    for (String className : storageClasses) {
      if (!storageClassExists(className)) {
        StorageClassWarning warning = new StorageClassWarning();
        warning.setStorageClass(className);
        warning.setMessage("Storage class '" + className + "' not found in global registry");
        warning.setSeverity(StorageClassWarning.SeverityEnum.WARNING);
        warnings.add(warning);
        allValid = false;
      }
    }

    result.setValid(allValid);
    result.setWarnings(warnings);
    result.setAvailableStorageClasses(
        storageClassRepository.findAll().stream()
            .map(StorageClassEntity::getName)
            .collect(Collectors.toList()));

    return result;
  }

  public StorageClassValidationResult validateDatacenterStorageClasses(
      UUID datacenterId, List<String> storageClasses) {

    StorageClassValidationResult result = validateStorageClasses(storageClasses);

    DatacenterEntity datacenter = datacenterRepository.findById(datacenterId).orElse(null);
    if (datacenter != null) {
      List<String> currentClasses =
          datacenter.getSettings() != null ? datacenter.getSettings().getStorageClasses() : null;

      if (currentClasses != null && !currentClasses.isEmpty()) {
        result.setAvailableStorageClasses(currentClasses);
      }
    }

    return result;
  }

  public StorageClassValidationResult validateTenantStorageClasses(
      UUID tenantId, UUID datacenterId, List<String> storageClasses) {

    List<String> datacenterClasses = getDatacenterStorageClasses(datacenterId);
    List<StorageClassWarning> warnings = new ArrayList<>();
    boolean allValid = true;

    for (String className : storageClasses) {
      if (!storageClassExists(className)) {
        StorageClassWarning warning = new StorageClassWarning();
        warning.setStorageClass(className);
        warning.setMessage("Storage class '" + className + "' not found in global registry");
        warning.setSeverity(StorageClassWarning.SeverityEnum.WARNING);
        warnings.add(warning);
        allValid = false;
      } else if (!datacenterClasses.isEmpty() && !datacenterClasses.contains(className)) {
        StorageClassWarning warning = new StorageClassWarning();
        warning.setStorageClass(className);
        warning.setMessage("Storage class '" + className + "' not available in datacenter");
        warning.setSeverity(StorageClassWarning.SeverityEnum.ERROR);
        warnings.add(warning);
        allValid = false;
      }
    }

    StorageClassValidationResult result = new StorageClassValidationResult();
    result.setValid(allValid);
    result.setWarnings(warnings);
    result.setAvailableStorageClasses(datacenterClasses);

    return result;
  }

  public List<String> getDatacenterStorageClasses(UUID datacenterId) {
    DatacenterEntity datacenter = datacenterRepository.findById(datacenterId).orElse(null);
    if (datacenter == null || datacenter.getSettings() == null) {
      return Collections.emptyList();
    }

    List<String> classes = datacenter.getSettings().getStorageClasses();
    return classes != null ? classes : Collections.emptyList();
  }
}
