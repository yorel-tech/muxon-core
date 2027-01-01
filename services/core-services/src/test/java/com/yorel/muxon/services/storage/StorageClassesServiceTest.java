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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.StorageClassOverride;
import com.yorel.muxon.api.model.StorageClassOverrides;
import com.yorel.muxon.controllers.StorageOverrideController;
import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.repository.StorageClassRepository;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The default class of a datacenter keeps its storage. */
class StorageClassesServiceTest {

  private final StorageClassRepository classes = mock(StorageClassRepository.class);
  private final StorageOverrideRepository overrides = mock(StorageOverrideRepository.class);
  private final DefaultStorageClassService defaults = mock(DefaultStorageClassService.class);
  private final StorageClassesService service =
      new StorageClassesService(classes, overrides, defaults);
  private final StorageOverrideController controller =
      new StorageOverrideController(overrides, defaults);
  private final StorageOverrideEntity proxmox = new StorageOverrideEntity();

  @BeforeEach
  void setUp() {
    proxmox.setId(UUID.randomUUID());
    proxmox.setStorageClassName("standard");
    proxmox.setProviderType("proxmox");
    proxmox.setProviderStorageNames(List.of("ceph"));
    when(classes.existsById("standard")).thenReturn(true);
    when(overrides.findById(proxmox.getId())).thenReturn(Optional.of(proxmox));
    when(overrides.findByStorageClassName("standard")).thenReturn(List.of(proxmox));
    when(overrides.save(any())).thenAnswer(call -> call.getArgument(0));
    doThrow(new IllegalStateException("default")).when(defaults).requireNotDefault("standard");
    doThrow(new IllegalStateException("default"))
        .when(defaults)
        .requireNotDefault("standard", Set.of("proxmox"));
  }

  private static StorageClassOverrides storages(ProviderType type, String... names) {
    return new StorageClassOverrides()
        .storageClassName("standard")
        .overrides(
            List.of(
                new StorageClassOverride()
                    .providerType(type)
                    .providerStorageNames(List.of(names))));
  }

  private static StorageOverrideEntity change(List<String> names) {
    StorageOverrideEntity change = new StorageOverrideEntity();
    change.setStorageClassName("standard");
    change.setProviderType("proxmox");
    change.setProviderStorageNames(names);
    return change;
  }

  @Test
  void theDefaultIsNotDeleted() {
    assertThrows(IllegalStateException.class, () -> service.deleteStorageClass("standard"));
    verify(classes, never()).deleteById(any());
  }

  @Test
  void theDefaultKeepsAStorageForEachProviderThatHadOne() {
    for (StorageClassOverrides without :
        List.of(
            storages(ProviderType.LIBVIRT, "pool"),
            storages(ProviderType.PROXMOX),
            new StorageClassOverrides().storageClassName("standard"))) {
      assertThrows(
          IllegalStateException.class,
          () -> service.replaceStorageClassOverrides("standard", without));
    }
    verify(overrides, never()).deleteByStorageClassName(any());

    service.replaceStorageClassOverrides("standard", storages(ProviderType.PROXMOX, "nfs"));
    verify(overrides).deleteByStorageClassName("standard");
  }

  @Test
  void theOverrideOfTheDefaultIsNotEmptiedOrDeleted() {
    assertThrows(
        IllegalStateException.class,
        () -> controller.updateOverride(proxmox.getId(), change(List.of())));
    assertThrows(IllegalStateException.class, () -> controller.deleteOverride(proxmox.getId()));
    verify(overrides, never()).deleteById(any());

    controller.updateOverride(proxmox.getId(), change(List.of("nfs")));
    verify(overrides).save(proxmox);
  }
}
