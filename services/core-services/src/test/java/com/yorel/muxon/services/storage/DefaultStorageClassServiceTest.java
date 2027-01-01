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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.StorageOverrideEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class DefaultStorageClassServiceTest {

  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final StorageOverrideRepository overrides = mock(StorageOverrideRepository.class);
  private final StorageClassValidationService classes = mock(StorageClassValidationService.class);
  private final DefaultStorageClassService service =
      new DefaultStorageClassService(datacenters, overrides, classes);
  private final DatacenterEntity datacenter = new DatacenterEntity();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
  private final StorageOverrideEntity override = new StorageOverrideEntity();

  @BeforeEach
  void setUp() {
    TenantEntity tenant = new TenantEntity();
    tenant.setId(UUID.randomUUID());
    datacenter.setId(UUID.randomUUID());
    datacenter.setSettings(new DatacenterSettings().defaultStorageClass("standard"));
    grant.setTenant(tenant);
    grant.setDatacenter(datacenter);
    override.setProviderStorageNames(List.of("ceph"));
    when(datacenters.findById(datacenter.getId())).thenReturn(Optional.of(datacenter));
    when(classes.storageClassExists("standard")).thenReturn(true);
    when(overrides.findByStorageClassNameAndProviderType("standard", "proxmox"))
        .thenReturn(Optional.of(override));
    allowed("fast", "standard");
  }

  private void allowed(String... names) {
    when(classes.getEffectiveStorageClasses(grant.getTenant().getId(), datacenter.getId()))
        .thenReturn(List.of(names));
  }

  /** A VM with one disk for each class. Null is a disk without one. */
  private static VmSpec vm(String storageClass, String... diskClasses) {
    return new VmSpec()
        .storage(
            new StorageSpec()
                .vmStorageClass(storageClass)
                .disks(
                    Stream.of(diskClasses)
                        .map(name -> new DiskSpec().sizeMb(1024).storageClass(name))
                        .toList()));
  }

  private String filledIn(VmSpec spec) {
    service.fillIn(grant, spec);
    return spec.getStorage() == null ? null : spec.getStorage().getVmStorageClass();
  }

  // What new VMs get

  @Test
  void aVmThatNamesNoClassGetsTheDefault() {
    assertEquals("standard", filledIn(new VmSpec()));
    assertEquals("standard", filledIn(vm(null)));
    assertEquals("standard", filledIn(vm(" ", (String) null)));
  }

  @Test
  void disksKeepTheClassThatTheyName() {
    VmSpec spec = vm(null, "fast", null);

    assertEquals("standard", filledIn(spec));
    assertEquals("fast", spec.getStorage().getDisks().getFirst().getStorageClass());
    assertNull(spec.getStorage().getDisks().getLast().getStorageClass());
  }

  @Test
  void aVmThatNamesItsClassesIsLeftAlone() {
    allowed("fast");

    assertEquals("fast", filledIn(vm("fast", (String) null)));
    assertNull(filledIn(vm(null, "fast", "fast")));
  }

  @Test
  void withoutADefaultNothingChanges() {
    datacenter.setSettings(new DatacenterSettings());
    assertNull(filledIn(vm(null, (String) null)));
    datacenter.setSettings(null);
    assertNull(filledIn(new VmSpec()));
  }

  @Test
  void aTenantThatCannotUseTheDefaultHasToChoose() {
    allowed("archive", "fast");

    assertRefused(
        "Choose a storage class. This tenant cannot use the default of the datacenter. It can use:"
            + " archive, fast",
        () -> service.fillIn(grant, new VmSpec()));
  }

  // The setting

  private void check(DatacenterSettings settings) {
    service.check(settings, ProviderType.PROXMOX);
  }

  @Test
  void aUsableDefaultIsAccepted() {
    assertDoesNotThrow(() -> check(new DatacenterSettings().defaultStorageClass("standard")));
    assertDoesNotThrow(
        () ->
            check(
                new DatacenterSettings()
                    .defaultStorageClass("standard")
                    .storageClasses(List.of("standard"))));
  }

  @Test
  void anEmptyDefaultRemovesIt() {
    DatacenterSettings settings = new DatacenterSettings().defaultStorageClass("");
    check(settings);
    assertNull(settings.getDefaultStorageClass());
  }

  @Test
  void aDefaultThatVmsCannotUseIsRefused() {
    assertRefused(
        "does not exist", () -> check(new DatacenterSettings().defaultStorageClass("gold")));
    assertRefused(
        "is not one of the storage classes of the datacenter",
        () ->
            check(
                new DatacenterSettings()
                    .defaultStorageClass("standard")
                    .storageClasses(List.of("fast"))));
    assertRefused(
        "has no storage for the provider type",
        () ->
            service.check(
                new DatacenterSettings().defaultStorageClass("standard"), ProviderType.LIBVIRT));
    override.setProviderStorageNames(List.of());
    assertRefused(
        "has no storage for the provider type",
        () -> check(new DatacenterSettings().defaultStorageClass("standard")));
  }

  // Classes in use as a default

  @Test
  void aDefaultCannotBeTakenAway() {
    when(datacenters.findNamesByDefaultStorageClass("standard")).thenReturn(List.of("Berlin"));
    when(datacenters.findNamesByDefaultStorageClass("standard", Set.of("proxmox")))
        .thenReturn(List.of("Berlin", "Oslo"));

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> service.requireNotDefault("standard"));
    assertTrue(refused.getMessage().contains("Berlin"), refused.getMessage());
    refused =
        assertThrows(
            IllegalStateException.class,
            () -> service.requireNotDefault("standard", Set.of("proxmox")));
    assertTrue(refused.getMessage().contains("Berlin, Oslo"), refused.getMessage());
    assertDoesNotThrow(() -> service.requireNotDefault("fast"));
    assertDoesNotThrow(() -> service.requireNotDefault("standard", Set.of()));
    assertDoesNotThrow(() -> service.requireNotDefault("standard", Set.of("libvirt")));
  }

  private static void assertRefused(String text, Runnable call) {
    ResponseStatusException refused = assertThrows(ResponseStatusException.class, call::run);
    assertEquals(422, refused.getStatusCode().value());
    assertTrue(refused.getReason().contains(text), refused.getReason());
  }
}
