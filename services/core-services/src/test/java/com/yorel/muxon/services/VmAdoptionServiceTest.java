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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.AdoptedVm;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.OsSpec;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.UnmanagedVm;
import com.yorel.muxon.api.model.VmAdoptRequest;
import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.Disk;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.ListedVm;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.VmDetails;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class VmAdoptionServiceTest {

  private final UUID datacenterId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();

  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final ProviderRepository providers = mock(ProviderRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final VmsService vmsService = mock(VmsService.class);
  private final AuditService audit = mock(AuditService.class);
  private final ProxmoxVmInventory inventory = mock(ProxmoxVmInventory.class);
  private final ObjectMapper mapper = new ObjectMapper();

  private final VmAdoptionService service =
      new VmAdoptionService(
          datacenters,
          providers,
          mock(NodeRepository.class),
          grants,
          vms,
          jobs,
          mock(IdpUserRepository.class),
          quota,
          vmsService,
          audit,
          mock(PlatformTransactionManager.class),
          mapper) {
        @Override
        ProxmoxVmInventory connect(ProviderEntity provider) {
          return inventory;
        }
      };

  private final ProviderEntity provider = new ProviderEntity();
  private final DatacenterEntity datacenter = new DatacenterEntity();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
  private final VmAdoptRequest request =
      new VmAdoptRequest().externalId("100").tenantDatacenterGrantId(grantId);

  @BeforeEach
  void setUp() {
    provider.setId(providerId);
    provider.setType(ProviderType.PROXMOX);
    NodeClusterEntity cluster = new NodeClusterEntity();
    cluster.setProvider(provider);
    datacenter.setId(datacenterId);
    datacenter.setNodeCluster(cluster);
    TenantEntity tenant = new TenantEntity();
    tenant.setId(tenantId);
    tenant.setName("acme");
    grant.setId(grantId);
    grant.setTenant(tenant);
    grant.setDatacenter(datacenter);

    when(datacenters.findByIdWithNodeClusterAndProvider(datacenterId))
        .thenReturn(Optional.of(datacenter));
    when(datacenters.existsById(datacenterId)).thenReturn(true);
    when(providers.findByIdForUpdate(providerId)).thenReturn(Optional.of(provider));
    when(grants.findById(grantId)).thenReturn(Optional.of(grant));
    when(grants.findByDatacenter_Id(datacenterId)).thenReturn(List.of(grant));
    when(vms.save(any()))
        .thenAnswer(
            call -> {
              VmEntity vm = call.getArgument(0);
              vm.setId(vmId);
              return vm;
            });
    when(inventory.read(100)).thenReturn(details("web", null, false));
  }

  @Test
  void listsOnlyVmsMuxonDoesNotManageAndSaysWhichCannotBeAdoptedNow() {
    when(inventory.list())
        .thenReturn(
            List.of(
                listed(100, "web", null),
                listed(101, "managed", null),
                listed(102, "saving", "backup"),
                listed(103, "new-vm", null)));
    when(vms.findManagedExternalIds(providerId)).thenReturn(Set.of("101"));
    // Proxmox names are DNS names, so Muxon turned the space into a dash.
    when(vms.findBeingCreated(providerId)).thenReturn(List.of(vm("new vm")));

    List<UnmanagedVm> found = service.listUnmanaged(datacenterId);

    assertEquals(
        List.of("100", "102", "103"), found.stream().map(UnmanagedVm::getExternalId).toList());
    assertNull(found.get(0).getBlockedReason());
    assertTrue(found.get(1).getBlockedReason().contains("backup"));
    assertTrue(found.get(2).getBlockedReason().startsWith("Muxon is creating"));
  }

  @Test
  void savesWhatProxmoxReportsAfterLockingAndCheckingLimits() {
    AdoptedVm adopted = service.adopt(datacenterId, request.storageClass("fast"));

    assertEquals(vmId, adopted.getId());
    assertEquals("acme", adopted.getTenantName());
    assertEquals("web", adopted.getName());
    assertNotNull(adopted.getAdoptedAt());
    InOrder order = inOrder(inventory, providers, quota, vms);
    order.verify(inventory).read(100);
    order.verify(providers).findByIdForUpdate(providerId);
    order.verify(quota).checkVmFits(eq(grantId), any());
    var saved = org.mockito.ArgumentCaptor.forClass(VmEntity.class);
    order.verify(vms).save(saved.capture());
    VmEntity vm = saved.getValue();
    assertEquals("100", vm.getExternalId());
    assertEquals(VmStatus.ACTIVE, vm.getStatus());
    assertEquals(List.of("10.0.0.5"), vm.getIpAddresses());
    VmSpec spec = mapper.readValue(vm.getSpec(), VmSpec.class);
    assertEquals(4, spec.getCompute().getCpus());
    assertEquals(8192, spec.getCompute().getMemorySizeMb());
    assertEquals(
        List.of(1024, 2048),
        spec.getStorage().getDisks().stream().map(DiskSpec::getSizeMb).toList());
    assertEquals(
        List.of(3, 1), spec.getStorage().getDisks().stream().map(DiskSpec::getSlot).toList());
    assertEquals(true, spec.getStorage().getDisks().get(0).getFixed());
    assertNull(spec.getStorage().getDisks().get(1).getFixed());
    assertEquals(
        List.of(0, 2), spec.getNetwork().getNics().stream().map(NicSpec::getSlot).toList());
    assertEquals("fast", spec.getStorage().getVmStorageClass());
    assertEquals(OsSpec.TypeEnum.LINUX, spec.getOs().getType());
    assertEquals(2, spec.getNetwork().getNics().size());
    assertTrue(spec.getNetwork().getNics().get(0).getIsPrimary());
    assertFalse(spec.getNetwork().getNics().get(1).getIsPrimary());
    verify(vmsService).requireAllowedStorageClasses(eq(tenantId), eq(grant), any());
    verify(audit).logAction(eq("vm:adopt"), any(), eq(grant.getTenant()), eq(vmId), any());
  }

  @Test
  void aNameCanBeChosen() {
    assertEquals("shop", service.adopt(datacenterId, request.name(" shop ")).getName());
  }

  @Test
  void refusesAVmMuxonAlreadyManages() {
    when(vms.findManagedExternalIds(providerId)).thenReturn(Set.of("100"));

    assertRefused(IllegalStateException.class);
  }

  @Test
  void refusesAVmMuxonIsCreating() {
    when(vms.findBeingCreated(providerId)).thenReturn(List.of(vm("web")));

    assertRefused(IllegalStateException.class);
  }

  @Test
  void refusesBusyVmsAndTemplates() {
    when(inventory.read(100)).thenReturn(details("web", "migrate", false));
    assertRefused(IllegalStateException.class);

    when(inventory.read(100)).thenReturn(details("web", null, true));
    assertRefused(IllegalStateException.class);
  }

  @Test
  void refusesANameInUse() {
    when(vms.findNamesInUse(grantId, List.of("web"))).thenReturn(List.of("web"));

    assertRefused(IllegalStateException.class);
  }

  @Test
  void refusesANameThatIsTooLong() {
    when(inventory.read(100)).thenReturn(details("w".repeat(64), null, false));

    assertRefused(IllegalArgumentException.class);
  }

  @Test
  void refusesAccessToAnotherDatacenter() {
    DatacenterEntity other = new DatacenterEntity();
    other.setId(UUID.randomUUID());
    grant.setDatacenter(other);

    ResponseStatusException refused = assertRefused(ResponseStatusException.class);
    assertEquals(422, refused.getStatusCode().value());
  }

  @Test
  void refusesAccessThatIsTurnedOff() {
    grant.setAccess(false);

    ResponseStatusException refused = assertRefused(ResponseStatusException.class);
    assertEquals(422, refused.getStatusCode().value());
  }

  @Test
  void refusesAVmThatDoesNotFitTheTenantsLimits() {
    doThrow(new QuotaExceededException(Map.of("maxVms", "VMs: 1 requested, 1 of 1 in use")))
        .when(quota)
        .checkVmFits(any(), any());

    assertRefused(QuotaExceededException.class);
  }

  @Test
  void refusesAStorageClassTheTenantCannotUse() {
    doThrow(new ResponseStatusException(org.springframework.http.HttpStatusCode.valueOf(422)))
        .when(vmsService)
        .requireAllowedStorageClasses(any(), any(), any());

    assertRefused(ResponseStatusException.class);
  }

  @Test
  void onlyProxmoxIsSupported() {
    provider.setType(ProviderType.LIBVIRT);

    assertRefused(IllegalArgumentException.class);
    assertThrows(IllegalArgumentException.class, () -> service.listUnmanaged(datacenterId));
  }

  @Test
  void proxmoxErrorsKeepTheirMeaning() {
    when(inventory.read(anyInt()))
        .thenThrow(new ProxmoxApiException(ProxmoxApiException.Kind.NOT_FOUND, -1, "no VM 100"));
    assertRefused(EntityNotFoundException.class);

    when(inventory.list())
        .thenThrow(new ProxmoxApiException(ProxmoxApiException.Kind.NETWORK, -1, "unreachable"));
    ResponseStatusException failed =
        assertThrows(ResponseStatusException.class, () -> service.listUnmanaged(datacenterId));
    assertEquals(502, failed.getStatusCode().value());
  }

  @Test
  void releaseRemovesOnlyTheRow() {
    VmEntity vm = adoptedVm();

    service.release(datacenterId, vmId);

    verify(vms).delete(vm);
    verify(audit).logAction(eq("vm:release"), any(), eq(grant.getTenant()), eq(vmId), any());
    verify(inventory, never()).read(anyInt());
  }

  @Test
  void releaseRefusesVmsThatWereNotAdoptedHere() {
    VmEntity vm = adoptedVm();
    assertThrows(EntityNotFoundException.class, () -> service.release(UUID.randomUUID(), vmId));

    vm.setAdoptedAt(null);
    assertThrows(EntityNotFoundException.class, () -> service.release(datacenterId, vmId));
    verify(vms, never()).delete(any());
  }

  @Test
  void releaseWaitsForTasks() {
    adoptedVm();
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(new JobEntity()));

    assertThrows(IllegalStateException.class, () -> service.release(datacenterId, vmId));
    verify(vms, never()).delete(any());
  }

  private <T extends Exception> T assertRefused(Class<T> type) {
    T refused = assertThrows(type, () -> service.adopt(datacenterId, request));
    verify(vms, never()).save(any());
    return refused;
  }

  private VmEntity adoptedVm() {
    VmEntity vm = vm("web");
    vm.setId(vmId);
    vm.setExternalId("100");
    vm.setStatus(VmStatus.ACTIVE);
    vm.setTenantDatacenterGrantId(grantId);
    vm.setAdoptedAt(Instant.now());
    when(vms.findById(vmId)).thenReturn(Optional.of(vm));
    return vm;
  }

  private static VmEntity vm(String name) {
    VmEntity vm = new VmEntity();
    vm.setId(UUID.randomUUID());
    vm.setName(name);
    return vm;
  }

  private static ListedVm listed(int vmid, String name, String lock) {
    return new ListedVm(vmid, name, "pve1", VmPowerState.ON, 2, 2048, lock);
  }

  private static VmDetails details(String name, String lock, boolean template) {
    return new VmDetails(
        100,
        name,
        "pve1",
        com.yorel.muxon.api.model.VmStatus.ACTIVE,
        VmPowerState.ON,
        4,
        8192,
        List.of(new Disk(3, 1024, true), new Disk(1, 2048, false)),
        List.of(0, 2),
        "linux",
        List.of("10.0.0.5"),
        "web.lan",
        lock,
        template);
  }
}
