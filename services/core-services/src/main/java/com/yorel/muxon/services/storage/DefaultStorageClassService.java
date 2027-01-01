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
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** The storage class that a datacenter gives to new VMs that name none. */
@Service
public class DefaultStorageClassService {

  private final DatacenterRepository datacenters;
  private final StorageOverrideRepository overrides;
  private final StorageClassValidationService storageClasses;

  public DefaultStorageClassService(
      DatacenterRepository datacenters,
      StorageOverrideRepository overrides,
      StorageClassValidationService storageClasses) {
    this.datacenters = datacenters;
    this.overrides = overrides;
    this.storageClasses = storageClasses;
  }

  /**
   * Checks the default in new settings, and turns an empty one into none.
   *
   * @throws ResponseStatusException with 422 if VMs could not use it
   */
  public void check(DatacenterSettings settings, ProviderType provider) {
    String name = settings.getDefaultStorageClass();
    if (name == null || name.isBlank()) {
      settings.setDefaultStorageClass(null);
      return;
    }
    if (!storageClasses.storageClassExists(name)) {
      throw unprocessable("The default storage class \"" + name + "\" does not exist");
    }
    List<String> offered = settings.getStorageClasses();
    if (offered != null && !offered.isEmpty() && !offered.contains(name)) {
      throw unprocessable(
          "The default storage class \""
              + name
              + "\" is not one of the storage classes of the datacenter");
    }
    // Without a storage for this provider, the disks would go to the fixed one again.
    String type = provider.getValue().toLowerCase(Locale.ROOT);
    boolean hasStorage =
        overrides
            .findByStorageClassNameAndProviderType(name, type)
            .map(StorageOverrideEntity::getProviderStorageNames)
            .filter(names -> !names.isEmpty())
            .isPresent();
    if (!hasStorage) {
      throw unprocessable(
          "The default storage class \""
              + name
              + "\" has no storage for the provider type "
              + provider.getValue());
    }
  }

  /** Gives the VM the default of its datacenter if one of its disks would have no class. */
  public void fillIn(TenantDatacenterGrantEntity grant, VmSpec spec) {
    UUID datacenterId = grant.getDatacenter().getId();
    String name =
        datacenters
            .findById(datacenterId)
            .map(DatacenterEntity::getSettings)
            .map(DatacenterSettings::getDefaultStorageClass)
            .orElse(null);
    StorageSpec storage = spec.getStorage();
    if (name == null || (storage != null && !isBlank(storage.getVmStorageClass()))) {
      return;
    }
    boolean hasClasses =
        storage != null
            && storage.getDisks() != null
            && !storage.getDisks().isEmpty()
            && storage.getDisks().stream().noneMatch(disk -> isBlank(disk.getStorageClass()));
    if (hasClasses) {
      return;
    }
    List<String> allowed =
        storageClasses.getEffectiveStorageClasses(grant.getTenant().getId(), datacenterId);
    if (!allowed.contains(name)) {
      throw unprocessable(
          "Choose a storage class. This tenant cannot use the default of the datacenter."
              + (allowed.isEmpty() ? "" : " It can use: " + String.join(", ", allowed)));
    }
    if (storage == null) {
      storage = new StorageSpec();
      spec.setStorage(storage);
    }
    storage.setVmStorageClass(name);
  }

  /**
   * @throws IllegalStateException if the class is the default of a datacenter
   */
  public void requireNotDefault(String storageClass) {
    requireNone(storageClass, datacenters.findNamesByDefaultStorageClass(storageClass));
  }

  /**
   * @param providerTypes those that the class no longer has a storage for, in lower case
   * @throws IllegalStateException if the class is the default of a datacenter of such a provider
   */
  public void requireNotDefault(String storageClass, Collection<String> providerTypes) {
    if (!providerTypes.isEmpty()) {
      requireNone(
          storageClass, datacenters.findNamesByDefaultStorageClass(storageClass, providerTypes));
    }
  }

  private static void requireNone(String storageClass, List<String> datacenters) {
    if (!datacenters.isEmpty()) {
      throw new IllegalStateException(
          "The storage class \""
              + storageClass
              + "\" is the default of the datacenter "
              + String.join(", ", datacenters)
              + ". Choose another default there first.");
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
