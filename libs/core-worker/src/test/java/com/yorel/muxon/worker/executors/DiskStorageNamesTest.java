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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class DiskStorageNamesTest {

  private final StorageOverrideRepository overrides = mock(StorageOverrideRepository.class);

  @BeforeEach
  void setUp() {
    override("fast-ssd", "nvme-zfs", "spare");
    override("capacity-hdd", "truenas-nfs");
  }

  @Test
  void usesTheDisksClassThenTheVmsDefaultClass() {
    assertEquals(
        List.of("nvme-zfs", "truenas-nfs"),
        resolve(
            "{\"storage\":{\"vmStorageClass\":\"fast-ssd\","
                + "\"disks\":[{},{\"storageClass\":\"capacity-hdd\"}]}}"));
  }

  @Test
  void defaultStorageWithoutAClassOrAnOverride() {
    assertEquals(
        List.of("", ""), resolve("{\"storage\":{\"disks\":[{},{\"storageClass\":\"balanced\"}]}}"));
  }

  @Test
  void theDiskOfAVmSentWithoutDisksFollowsTheDefaultClass() {
    assertEquals(List.of("nvme-zfs"), resolve("{\"storage\":{\"vmStorageClass\":\"fast-ssd\"}}"));
  }

  private List<String> resolve(String spec) {
    return DiskStorageNames.resolve(new ObjectMapper().readTree(spec), "proxmox-1234", overrides);
  }

  private void override(String storageClass, String... names) {
    StorageOverrideEntity entity = new StorageOverrideEntity();
    entity.setProviderStorageNames(List.of(names));
    when(overrides.findByStorageClassNameAndProviderType(storageClass, "proxmox"))
        .thenReturn(Optional.of(entity));
  }
}
