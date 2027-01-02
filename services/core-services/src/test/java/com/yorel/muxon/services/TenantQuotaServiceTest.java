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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.web.exceptions.CapacityException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

class TenantQuotaServiceTest {

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmRepository vmRepository = mock(VmRepository.class);
  private final EntityManager entityManager = mock(EntityManager.class);
  private final UUID grantId = UUID.randomUUID();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();

  private TenantQuotaService service;

  @BeforeEach
  void setUp() {
    service = new TenantQuotaService(vmRepository, objectMapper);
    grant.setId(grantId);
    ReflectionTestUtils.setField(service, "entityManager", entityManager);
    when(entityManager.find(TenantDatacenterGrantEntity.class, grantId)).thenReturn(grant);
  }

  @Test
  void allowsVmThatExactlyReachesEveryLimit() {
    grant.setLimits(Map.of("maxVms", 2, "maxCpus", 6, "maxMemoryGb", 12, "maxStorageGb", 60));
    existing(vm(2, 4096, disk(20480, null)));

    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(4, 8192, disk(40960, null))));
    verify(entityManager).refresh(grant, LockModeType.PESSIMISTIC_WRITE);
  }

  @Test
  void reportsEveryExceededLimit() {
    grant.setLimits(Map.of("maxVms", 1, "maxCpus", 5, "maxMemoryGb", 11, "maxStorageGb", 59));
    existing(vm(2, 4096, disk(20480, null)));

    QuotaExceededException ex =
        assertThrows(
            QuotaExceededException.class,
            () -> service.checkVmFits(grantId, vm(4, 8192, disk(30720, null), disk(10240, null))));

    assertEquals(
        Set.of("maxVms", "maxCpus", "maxMemoryGb", "maxStorageGb"), ex.getViolations().keySet());
    assertEquals("vCPUs: 4 requested, 2 of 5 in use", ex.getViolations().get("maxCpus"));
    assertTrue(ex.getMessage().contains("storage: 40 GB requested, 20 of 59 GB in use"));
  }

  @Test
  void aChangeIsCheckedOnlyInWhatGrows() {
    grant.setLimits(Map.of("maxVms", 1, "maxCpus", 4, "maxMemoryGb", 4, "maxStorageGb", 30));
    VmSpec current = vm(2, 8192, disk(20480, null));
    existing(current);

    // Memory is already over the limit, so it may stay or shrink but not grow.
    assertDoesNotThrow(
        () -> service.checkChangeFits(grantId, current, vm(4, 8192, disk(30720, null))));
    assertDoesNotThrow(
        () -> service.checkChangeFits(grantId, current, vm(1, 4096, disk(20480, null))));
    QuotaExceededException ex =
        assertThrows(
            QuotaExceededException.class,
            () -> service.checkChangeFits(grantId, current, vm(5, 9216, disk(40960, null))));
    assertEquals(Set.of("maxCpus", "maxMemoryGb", "maxStorageGb"), ex.getViolations().keySet());
  }

  @Test
  void comparesMemoryInMegabytesSoPartialGigabytesCount() {
    grant.setLimits(Map.of("maxMemoryGb", 4));
    existing(vm(1, 3584));

    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(1, 512)));
    assertThrows(QuotaExceededException.class, () -> service.checkVmFits(grantId, vm(1, 513)));
  }

  @Test
  void unsetLimitIsUnlimitedAndZeroAllowsNothing() {
    existing();
    grant.setLimits(null);
    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(128, 1048576)));

    grant.setLimits(Map.of("maxMemoryGb", 2048));
    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(128, 1048576)));

    grant.setLimits(Map.of("maxCpus", 0));
    assertThrows(QuotaExceededException.class, () -> service.checkVmFits(grantId, vm(1, 512)));
  }

  @Test
  void enforcesPerClassLimitsUsingTheVmDefaultClass() {
    grant.setLimits(Map.of("storageClassLimitsGb", Map.of("ssd", 100)));
    VmSpec used = vm(1, 512, disk(61440, null), disk(512000, "hdd"));
    used.getStorage().setVmStorageClass("ssd");
    existing(used);

    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(1, 512, disk(40960, "ssd"))));
    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(1, 512, disk(512000, "hdd"))));
    QuotaExceededException ex =
        assertThrows(
            QuotaExceededException.class,
            () -> service.checkVmFits(grantId, vm(1, 512, disk(40961, "ssd"))));
    assertEquals(Set.of("storageClassLimitsGb.ssd"), ex.getViolations().keySet());
  }

  @Test
  void countsVmsStoredWithoutASpecAsVmsOnly() {
    when(vmRepository.findSpecsCountedAgainstGrant(grantId)).thenReturn(List.of("{}"));

    TenantQuotaService.Usage usage = service.getUsage(grantId);

    assertEquals(1, usage.vms());
    assertEquals(0, usage.cpus());
  }

  private void existing(VmSpec... specs) {
    when(vmRepository.findSpecsCountedAgainstGrant(grantId))
        .thenReturn(Stream.of(specs).map(objectMapper::writeValueAsString).toList());
  }

  private static VmSpec vm(int cpus, int memoryMb, DiskSpec... disks) {
    ComputeSpec compute = new ComputeSpec();
    compute.setCpus(cpus);
    compute.setMemorySizeMb(memoryMb);
    StorageSpec storage = new StorageSpec();
    storage.setDisks(List.of(disks));
    VmSpec spec = new VmSpec();
    spec.setCompute(compute);
    spec.setStorage(storage);
    return spec;
  }

  private static DiskSpec disk(int sizeMb, String storageClass) {
    DiskSpec disk = new DiskSpec();
    disk.setSizeMb(sizeMb);
    disk.setStorageClass(storageClass);
    return disk;
  }

  @Test
  void devicesNeedALimitOfTheirOwn() {
    existing(vm(1, 512).devices(List.of(new DeviceRequest().type("gpu").count(1))));
    VmSpec two = vm(1, 512).devices(List.of(new DeviceRequest().type("gpu").count(2)));

    grant.setLimits(null);
    assertThrows(QuotaExceededException.class, () -> service.checkVmFits(grantId, two));
    grant.setLimits(Map.of("maxVms", 10));
    assertThrows(QuotaExceededException.class, () -> service.checkVmFits(grantId, two));
    grant.setLimits(Map.of("devices", Map.of("gpu", 2)));
    QuotaExceededException ex =
        assertThrows(QuotaExceededException.class, () -> service.checkVmFits(grantId, two));
    assertEquals(
        Map.of("devices.gpu", "devices of the type gpu: 2 requested, 1 of 2 in use"),
        ex.getViolations());
    grant.setLimits(Map.of("devices", Map.of("gpu", 3)));
    assertDoesNotThrow(() -> service.checkVmFits(grantId, two));
    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(1, 512)));

    assertDoesNotThrow(() -> service.checkDeviceFits(grantId, "gpu"));
    assertThrows(QuotaExceededException.class, () -> service.checkDeviceFits(grantId, "dongle"));
    grant.setLimits(Map.of("devices", Map.of("gpu", 1)));
    assertThrows(QuotaExceededException.class, () -> service.checkDeviceFits(grantId, "gpu"));
  }

  // Guarantees

  private void guaranteed(int percent, int maxCpus, int maxMemoryGb) {
    grant.setLimits(Map.of("maxCpus", maxCpus, "maxMemoryGb", maxMemoryGb));
    grant.setGuaranteedCpuPercent(percent);
    grant.setGuaranteedMemoryPercent(percent);
  }

  private static VmSpec own(VmSpec spec, Double cpus, Long memoryMb) {
    spec.getCompute().setGuaranteedCpus(cpus);
    spec.getCompute().setGuaranteedMemoryMb(memoryMb);
    return spec;
  }

  private CapacityException refusedGuarantee(VmSpec spec) {
    CapacityException refused =
        assertThrows(CapacityException.class, () -> service.checkVmFits(grantId, spec));
    assertEquals("GUARANTEE_EXCEEDED", refused.getCode());
    return refused;
  }

  @Test
  void theShareOfTheLimitsCoversEveryVm() {
    guaranteed(50, 8, 8);
    existing(vm(4, 4096));

    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(4, 4096)));
  }

  @Test
  void aVmCanHaveMoreWhileSomeIsLeft() {
    guaranteed(50, 100, 100);
    existing(own(vm(4, 40960), 4.0, 40960L));

    assertDoesNotThrow(() -> service.checkVmFits(grantId, own(vm(10, 10240), 10.0, 10240L)));
    assertTrue(
        refusedGuarantee(own(vm(10, 10241), 10.0, 10241L))
            .getMessage()
            .contains("10 GB of memory."));
  }

  @Test
  void aUsedUpGuaranteeRefusesTheDefaultAndAllowsNone() {
    guaranteed(50, 8, 8);
    existing(own(vm(4, 4096), 4.0, 4096L));

    refusedGuarantee(vm(2, 1024));
    assertDoesNotThrow(() -> service.checkVmFits(grantId, own(vm(2, 1024), 0.0, 0L)));
  }

  @Test
  void withoutAShareNothingCanBeGuaranteed() {
    grant.setLimits(Map.of());
    existing();

    assertDoesNotThrow(() -> service.checkVmFits(grantId, vm(2, 1024)));
    refusedGuarantee(own(vm(2, 1024), 1.0, null));
  }

  @Test
  void aChangeIsCheckedOnlyInTheGuaranteeThatGrows() {
    guaranteed(10, 10, 10);
    VmSpec now = own(vm(4, 8192), 4.0, 4096L);
    existing(now);

    assertDoesNotThrow(() -> service.checkChangeFits(grantId, now, own(vm(4, 8192), 3.0, 4096L)));
    assertThrows(
        CapacityException.class,
        () -> service.checkChangeFits(grantId, now, own(vm(4, 8192), 3.0, 4097L)));
  }

  @Test
  void aVmThatIsAdoptedGetsWhatIsLeft() {
    guaranteed(50, 8, 8);
    existing(own(vm(4, 4096), 3.5, 1024L));
    VmSpec adopted = vm(4, 4096);
    service.fitGuarantee(grantId, adopted);

    assertEquals(0.5, adopted.getCompute().getGuaranteedCpus());
    assertNull(adopted.getCompute().getGuaranteedMemoryMb());
    assertDoesNotThrow(() -> service.checkVmFits(grantId, adopted));
  }
}
