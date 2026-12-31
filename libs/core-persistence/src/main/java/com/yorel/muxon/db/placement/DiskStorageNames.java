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
package com.yorel.muxon.db.placement;

import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

/** Picks the hypervisor storage for each of a new VM's disks from the disk's storage class. */
public final class DiskStorageNames {

  private DiskStorageNames() {}

  /**
   * One entry per disk, in disk order: the first storage named by the storage override for the
   * disk's class and the provider's type, or "" for the provider's default where the disk has no
   * class or the class has no override.
   *
   * @param spec the VM spec; may be null
   * @param providerId the VM provider's id, such as {@code proxmox-<uuid>}
   */
  public static List<String> resolve(
      JsonNode spec, String providerId, StorageOverrideRepository overrides) {
    if (spec == null) {
      return List.of();
    }
    String providerType = providerId.split("-", 2)[0].toLowerCase(Locale.ROOT);
    JsonNode storage = spec.path("storage");
    String defaultClass = storage.path("vmStorageClass").asString("");
    List<JsonNode> disks = new ArrayList<>();
    storage.path("disks").forEach(disks::add);
    if (disks.isEmpty()) {
      // The VM still gets one disk.
      disks.add(storage.path("disks"));
    }
    return disks.stream()
        .map(
            disk -> {
              String own = disk.path("storageClass").asString("");
              String storageClass = own.isBlank() ? defaultClass : own;
              if (storageClass.isBlank()) {
                return "";
              }
              return overrides
                  .findByStorageClassNameAndProviderType(storageClass, providerType)
                  .map(StorageOverrideEntity::getProviderStorageNames)
                  .filter(names -> !names.isEmpty())
                  .map(names -> names.get(0))
                  .orElse("");
            })
        .toList();
  }
}
