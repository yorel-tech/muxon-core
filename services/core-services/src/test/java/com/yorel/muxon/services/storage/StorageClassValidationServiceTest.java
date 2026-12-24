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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.StorageClassEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.StorageClassRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class StorageClassValidationServiceTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final StorageClassRepository storageClasses = mock(StorageClassRepository.class);
  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final DatacenterEntity datacenter = new DatacenterEntity();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();

  private final StorageClassValidationService service = new StorageClassValidationService();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "storageClassRepository", storageClasses);
    ReflectionTestUtils.setField(service, "datacenterRepository", datacenters);
    ReflectionTestUtils.setField(service, "tenantDatacenterGrantRepository", grants);
    when(storageClasses.findAll())
        .thenReturn(
            Stream.of("fast-ssd", "balanced", "archive")
                .map(StorageClassValidationServiceTest::storageClass)
                .toList());
    when(datacenters.findById(datacenterId)).thenReturn(Optional.of(datacenter));
    when(grants.findByTenant_IdAndDatacenter_Id(tenantId, datacenterId))
        .thenReturn(Optional.of(grant));
  }

  @Test
  void allRegisteredClassesWhenNothingIsRestricted() {
    assertEquals(List.of("archive", "balanced", "fast-ssd"), effective());

    datacenter.setSettings(classes());
    grant.setOverrideSettings(classes());
    assertEquals(List.of("archive", "balanced", "fast-ssd"), effective());
  }

  @Test
  void emptyOverrideKeepsTheDatacenterList() {
    datacenter.setSettings(classes("balanced"));
    grant.setOverrideSettings(classes());

    assertEquals(List.of("balanced"), effective());
  }

  @Test
  void overrideCannotAddToTheDatacenterList() {
    datacenter.setSettings(classes("balanced", "archive"));
    grant.setOverrideSettings(classes("balanced", "fast-ssd"));

    assertEquals(List.of("balanced"), effective());
  }

  @Test
  void unregisteredClassesAreLeftOut() {
    grant.setOverrideSettings(classes("gold", "balanced"));

    assertEquals(List.of("balanced"), effective());
  }

  @Test
  void noneWithoutAGrant() {
    when(grants.findByTenant_IdAndDatacenter_Id(tenantId, datacenterId))
        .thenReturn(Optional.empty());

    assertEquals(List.of(), effective());
  }

  private List<String> effective() {
    return service.getEffectiveStorageClasses(tenantId, datacenterId);
  }

  private static DatacenterSettings classes(String... names) {
    DatacenterSettings settings = new DatacenterSettings();
    settings.setStorageClasses(List.of(names));
    return settings;
  }

  private static StorageClassEntity storageClass(String name) {
    StorageClassEntity entity = new StorageClassEntity();
    entity.setName(name);
    return entity;
  }
}
