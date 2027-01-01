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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.grpc.workflow.v1.BackUpVMRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.RestoreVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.providers.backup.BackupContents;
import com.yorel.muxon.services.VmBackupService.NewBackup;
import com.yorel.muxon.services.VmBackupService.Source;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.backup.VmBackups;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class VmBackupServiceTest {

  private final VmRepository vms = mock(VmRepository.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final VmsService vmsService = mock(VmsService.class);
  private final LeaseService leases = mock(LeaseService.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);
  private final ObjectMapper json = new ObjectMapper();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final VmEntity vm = new VmEntity();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
  private final Source source =
      new Source(
          UUID.randomUUID(),
          providerId,
          "nas:backup/1",
          new BackupContents(
              "inside",
              8,
              4096,
              List.of(
                  new BackupContents.Disk(0, 20480, false), new BackupContents.Disk(2, 1024, true)),
              1,
              "linux",
              null));
  private VmBackupService service;

  @BeforeEach
  void setUp() {
    vmsService.defaultStorageClasses = mock(DefaultStorageClassService.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    service =
        new VmBackupService(
            vms,
            grants,
            quota,
            vmsService,
            new VmDayTwoService(
                vms, mock(VmSnapshotRepository.class), jobs, quota, workflow, json, transactions),
            leases,
            workflow,
            json,
            transactions);
    grant.setId(UUID.randomUUID());
    vm.setId(UUID.randomUUID());
    vm.setName("web");
    vm.setTenantDatacenterGrantId(grant.getId());
    vm.setExternalId("101");
    vm.setStatus(VmStatus.STOPPED);
    vm.setSpec(
        "{\"compute\":{\"cpus\":2,\"memorySizeMb\":8192},\"network\":{\"nics\":[{\"slot\":0}]},"
            + "\"storage\":{\"vmStorageClass\":\"gold\",\"disks\":["
            + "{\"sizeMb\":40960,\"storageClass\":\"fast\"},{\"sizeMb\":512,\"slot\":5}]}}");
    when(vms.findByIdAndTenantId(vm.getId(), tenantId)).thenReturn(Optional.of(vm));
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(vms.save(any()))
        .thenAnswer(
            call -> {
              VmEntity saved = call.getArgument(0);
              if (saved.getId() == null) {
                saved.setId(UUID.randomUUID());
              }
              return saved;
            });
    when(grants.findByIdAndTenant_Id(grant.getId(), tenantId)).thenReturn(Optional.of(grant));
    JobResponse job = JobResponse.newBuilder().setJobId(jobId.toString()).build();
    when(workflow.backUpVM(any())).thenReturn(job);
    when(workflow.deleteVMBackup(any())).thenReturn(job);
    when(workflow.restoreVM(any())).thenReturn(job);
  }

  private final boolean[] recorded = new boolean[1];
  private final boolean[] undone = new boolean[1];

  private UUID backUp() {
    return service.backUp(
        tenantId,
        vm.getId(),
        providerId,
        new NewBackup(UUID.randomUUID(), "nas", true),
        () -> recorded[0] = true,
        () -> undone[0] = true);
  }

  private UUID restoreOver(NewBackup safety) {
    return service.restoreOver(
        tenantId, vm.getId(), source, safety, found -> recorded[0] = true, () -> undone[0] = true);
  }

  private VmBackupService.Started restoreAsNew(UUID grantId, UUID policyId) {
    return service.restoreAsNew(
        tenantId,
        source,
        new VmBackupService.NewVm(
            grantId,
            "copy",
            null,
            "gold",
            List.of(new NicSpec().subnetId(UUID.randomUUID()).isPrimary(true)),
            null,
            policyId,
            true,
            Map.of("name", "copy"),
            "please"));
  }

  @Test
  void anIdleVmIsBackedUp() {
    assertEquals(jobId, backUp());

    ArgumentCaptor<BackUpVMRequest> sent = ArgumentCaptor.forClass(BackUpVMRequest.class);
    verify(workflow).backUpVM(sent.capture());
    assertEquals("nas", sent.getValue().getStorage());
    assertTrue(sent.getValue().getProtected());
    assertTrue(recorded[0]);
    assertFalse(undone[0]);
  }

  @Test
  void aBusyOrBrokenVmIsNotBackedUp() {
    vm.setStatus(VmStatus.ERROR);
    assertThrows(IllegalStateException.class, this::backUp);
    vm.setStatus(VmStatus.ACTIVE);
    busy();
    assertThrows(IllegalStateException.class, this::backUp);

    assertFalse(recorded[0]);
    verifyNoInteractions(workflow);
  }

  @Test
  void whatWasRecordedIsUndoneWhenNobodyTakesTheJob() {
    when(workflow.backUpVM(any())).thenThrow(new IllegalStateException("down"));
    when(workflow.restoreVM(any())).thenThrow(new IllegalStateException("down"));

    assertThrows(IllegalStateException.class, this::backUp);
    assertTrue(undone[0]);
    undone[0] = false;
    assertThrows(IllegalStateException.class, () -> restoreOver(null));
    assertTrue(undone[0]);
    assertEquals(null, vm.getReservedSpec());
    assertThrows(IllegalStateException.class, () -> restoreAsNew(grant.getId(), null));
    verify(vms).markCreateDispatchFailed(any());
  }

  @Test
  void restoringOverAVmTakesTheSizeOfTheBackupAndKeepsTheRest() {
    NewBackup safety = new NewBackup(UUID.randomUUID(), "nas", true);
    restoreOver(safety);

    ArgumentCaptor<RestoreVMRequest> sent = ArgumentCaptor.forClass(RestoreVMRequest.class);
    verify(workflow).restoreVM(sent.capture());
    assertTrue(sent.getValue().getReplace());
    assertEquals(safety.id().toString(), sent.getValue().getBackupId());
    var spec = json.readTree(sent.getValue().getSpecJson());
    assertEquals(8, spec.path("compute").path("cpus").asInt());
    assertEquals(4096, spec.path("compute").path("memorySizeMb").asInt());
    assertEquals(1, spec.path("network").path("nics").size());
    var storage = spec.path("storage");
    assertEquals("gold", storage.path("vmStorageClass").asString());
    assertEquals(2, storage.path("disks").size());
    assertEquals("fast", storage.path("disks").path(0).path("storageClass").asString());
    assertEquals(20480, storage.path("disks").path(0).path("sizeMb").asInt());
    // Both the old and the new disks can exist while it runs.
    var reserved = json.readTree(vm.getReservedSpec());
    assertEquals(8, reserved.path("compute").path("cpus").asInt());
    assertEquals(8192, reserved.path("compute").path("memorySizeMb").asInt());
    assertEquals(3, reserved.path("storage").path("disks").size());
  }

  @Test
  void refusesToReplaceAVm() {
    vm.setStatus(VmStatus.ACTIVE);
    assertThrows(IllegalStateException.class, () -> restoreOver(null));
    vm.setStatus(VmStatus.ERROR);
    vm.setExternalId(null);
    assertThrows(IllegalStateException.class, () -> restoreOver(null));
    vm.setExternalId("101");
    service.setActions(VmActionPoliciesForTests.closing(vm.getId(), VmAction.SNAPSHOTS));
    assertThrows(VmActionClosedException.class, () -> restoreOver(null));
    service.setActions(com.yorel.muxon.services.actions.VmActions.NONE);
    doThrow(new QuotaExceededException(Map.of("maxCpus", "too many")))
        .when(quota)
        .checkChangeFits(eq(grant.getId()), any(), any());
    assertThrows(QuotaExceededException.class, () -> restoreOver(null));

    verifyNoInteractions(workflow);
    assertFalse(recorded[0]);
  }

  @Test
  void aCopyIsANewVmWithTheSizeInTheBackup() {
    ApprovalsForTests.Recording approvals = ApprovalsForTests.recording();
    service.setApprovals(approvals.approvals());

    VmBackupService.Started started = restoreAsNew(grant.getId(), null);

    assertEquals(jobId, started.jobId());
    ArgumentCaptor<VmEntity> saved = ArgumentCaptor.forClass(VmEntity.class);
    verify(vms).save(saved.capture());
    assertEquals(started.vmId(), saved.getValue().getId());
    assertEquals(VmStatus.PENDING, saved.getValue().getStatus());
    assertNotNull(saved.getValue().getSubnetId());
    GovernedChange asked = approvals.only();
    assertEquals(GovernedChange.Kind.VM_CREATE, asked.kind());
    assertEquals(8, asked.vms().getFirst().after().getCompute().getCpus());
    assertEquals("please", asked.note());
    verify(vmsService).validatePlacement(eq(tenantId), eq(grant.getId()), any(), any());
    verify(vmsService.defaultStorageClasses).fillIn(eq(grant), any());
    verify(vmsService).requireAllowedStorageClasses(eq(tenantId), eq(grant), any());
    verify(vmsService).requireFreeNames(grant.getId(), List.of("copy"));
    verify(quota).checkVmFits(eq(grant.getId()), any());
    verify(leases).created(any(), any());
  }

  @Test
  void aCopyThatWaitsForApprovalLeavesNothing() {
    service.setApprovals(ApprovalsForTests.holding());

    assertThrows(ApprovalsForTests.Held.class, () -> restoreAsNew(grant.getId(), null));

    verify(vms, never()).save(any());
    verifyNoInteractions(workflow);
  }

  @Test
  void aCopyNeedsADatacenterOfTheTenantAndCoreHasNoPolicies() {
    assertThrows(EntityNotFoundException.class, () -> restoreAsNew(UUID.randomUUID(), null));
    service.setBackups(VmBackups.NONE);
    ResponseStatusException refused =
        assertThrows(
            ResponseStatusException.class, () -> restoreAsNew(grant.getId(), UUID.randomUUID()));
    assertEquals(422, refused.getStatusCode().value());
    verifyNoInteractions(workflow);
  }

  @Test
  void aBackupIsDeletedAlsoWhenItsVmIsGone() {
    assertEquals(
        jobId,
        service.deleteBackup(UUID.randomUUID(), providerId, UUID.randomUUID(), "nas:backup/1"));
  }

  private void busy() {
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(new JobEntity()));
  }
}
