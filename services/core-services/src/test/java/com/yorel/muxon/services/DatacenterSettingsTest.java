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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.services.capacity.DatacenterCapacityService;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

/** The default storage class in the settings of a datacenter. */
class DatacenterSettingsTest {

  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final DefaultStorageClassService defaults = mock(DefaultStorageClassService.class);
  private final DatacenterCapacityService capacity = mock(DatacenterCapacityService.class);
  private final DatacentersService service = new DatacentersService();
  private final DatacenterEntity datacenter = new DatacenterEntity();
  private final UUID id = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "datacenterRepository", datacenters);
    ReflectionTestUtils.setField(service, "defaultStorageClasses", defaults);
    ReflectionTestUtils.setField(service, "capacity", capacity);
    when(capacity.change(eq(id), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
    ProviderEntity provider = new ProviderEntity();
    provider.setType(ProviderType.PROXMOX);
    NodeClusterEntity cluster = new NodeClusterEntity();
    cluster.setProvider(provider);
    datacenter.setNodeCluster(cluster);
    datacenter.setSettings(
        new DatacenterSettings()
            .defaultStorageClass("standard")
            .storageClasses(List.of("standard", "fast"))
            .networkDomains(List.of("private")));
    when(datacenters.findById(id)).thenReturn(Optional.of(datacenter));
  }

  @Test
  void aChangeOfAnotherSettingKeepsTheDefault() {
    service.updateDatacenterSettings(id, new DatacenterSettings().vmClasses(List.of("small")));

    assertEquals("standard", datacenter.getSettings().getDefaultStorageClass());
    assertEquals(List.of("private"), datacenter.getSettings().getNetworkDomains());
    verify(defaults)
        .check(
            argThat(settings -> settings.getStorageClasses().size() == 2),
            eq(ProviderType.PROXMOX));
  }

  @Test
  void theSwitchForOvercommitKeepsTheDefault() {
    DatacenterSettings off =
        service.updateDatacenterSettings(
            id, new DatacenterSettings().memoryOvercommitAllowed(false));

    assertEquals("standard", off.getDefaultStorageClass());
    assertEquals(false, off.getMemoryOvercommitAllowed());
    assertEquals(BigDecimal.ONE, datacenter.getMemoryRatio());
    assertEquals("standard", datacenter.getSettings().getDefaultStorageClass());
  }

  @Test
  void theDefaultKeepsTheSwitchForOvercommit() {
    datacenter.setMemoryRatio(BigDecimal.ONE);

    DatacenterSettings changed =
        service.updateDatacenterSettings(id, new DatacenterSettings().defaultStorageClass("fast"));

    assertEquals("fast", changed.getDefaultStorageClass());
    assertEquals(false, changed.getMemoryOvercommitAllowed());
  }

  @Test
  void theDefaultCanBeChanged() {
    service.updateDatacenterSettings(id, new DatacenterSettings().defaultStorageClass("fast"));
    assertEquals("fast", datacenter.getSettings().getDefaultStorageClass());
  }

  @Test
  void replacingTheSettingsWithoutADefaultRemovesIt() {
    service.replaceDatacenterSettings(id, new DatacenterSettings());
    assertNull(datacenter.getSettings().getDefaultStorageClass());
  }

  /** The list and the default are checked together, also when only the list changes. */
  @Test
  void refusedSettingsLeaveTheDatacenterAsItWas() {
    doThrow(new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "no"))
        .when(defaults)
        .check(any(), any());
    DatacenterSettings change = new DatacenterSettings().storageClasses(List.of("fast"));

    assertThrows(ResponseStatusException.class, () -> service.updateDatacenterSettings(id, change));
    assertThrows(
        ResponseStatusException.class, () -> service.replaceDatacenterSettings(id, change));

    assertEquals(List.of("standard", "fast"), datacenter.getSettings().getStorageClasses());
    verify(datacenters, never()).save(any());
  }
}
