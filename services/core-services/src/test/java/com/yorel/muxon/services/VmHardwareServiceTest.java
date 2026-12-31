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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.DeviceState;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmDiskAddRequest;
import com.yorel.muxon.api.model.VmNicAddRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class VmHardwareServiceTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final VmRepository vms = mock(VmRepository.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final VmsService vmsService = mock(VmsService.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmHardwareService service = new VmHardwareService();
  private final VmEntity vm = new VmEntity();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "vmRepository", vms);
    ReflectionTestUtils.setField(service, "jobRepository", jobs);
    ReflectionTestUtils.setField(service, "grantRepository", grants);
    ReflectionTestUtils.setField(service, "tenantQuotaService", quota);
    ReflectionTestUtils.setField(service, "vmsService", vmsService);
    ReflectionTestUtils.setField(service, "vmWorkflowStub", workflow);
    ReflectionTestUtils.setField(service, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(
        service, "transactionManager", mock(PlatformTransactionManager.class));
    ReflectionTestUtils.setField(service, "entityManager", mock(EntityManager.class));
    vm.setId(UUID.randomUUID());
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setStatus(VmStatus.ACTIVE);
    vm.setCreatedAt(Instant.now());
    vm.setSpec("{\"storage\":{\"disks\":[{\"sizeMb\":10240},{\"sizeMb\":2048}]}}");
    grant.setId(vm.getTenantDatacenterGrantId());
    when(vms.findByIdAndTenantId(vm.getId(), tenantId)).thenReturn(Optional.of(vm));
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(grants.findByIdAndTenant_Id(grant.getId(), tenantId)).thenReturn(Optional.of(grant));
    when(workflow.changeDevice(any()))
        .thenReturn(JobResponse.newBuilder().setJobId(jobId.toString()).build());
  }

  @Test
  void newDiskIsRecordedAsAddingInTheNextFreeSlot() {
    assertEquals(jobId, service.addDisk(tenantId, vm.getId(), disk(4096)).getOperationId());

    DiskSpec added = disks().get(2);
    assertEquals(2, added.getSlot());
    assertEquals(4096, added.getSizeMb());
    assertEquals(DeviceState.ADDING, added.getState());
    assertEquals(0, disks().get(0).getSlot());
    verify(quota).checkDiskFits(grant.getId(), 4096, null);
    ArgumentCaptor<ChangeVMDeviceRequest> sent =
        ArgumentCaptor.forClass(ChangeVMDeviceRequest.class);
    verify(workflow).changeDevice(sent.capture());
    assertEquals("disk", sent.getValue().getDeviceKind());
    assertEquals("add", sent.getValue().getAction());
    assertEquals(2, sent.getValue().getSlot());
  }

  @Test
  void refusesWhatTheBlueprintOfTheVmClosed() {
    service.setActions(VmActionPoliciesForTests.closing(vm.getId(), VmAction.DISKS));
    String before = vm.getSpec();

    assertThrows(
        VmActionClosedException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));
    assertThrows(VmActionClosedException.class, () -> service.removeDisk(tenantId, vm.getId(), 1));
    assertEquals(before, vm.getSpec());
    verifyNoInteractions(workflow);

    // Only what is closed.
    service.setActions(VmActionPoliciesForTests.closing(vm.getId(), VmAction.NETWORK_CARDS));
    service.addDisk(tenantId, vm.getId(), disk(4096));
    assertThrows(VmActionClosedException.class, () -> service.removeNic(tenantId, vm.getId(), 1));
  }

  @Test
  void slotOfARemovedDiskIsUsedAgain() {
    vm.setSpec("{\"storage\":{\"disks\":[{\"sizeMb\":1,\"slot\":0},{\"sizeMb\":1,\"slot\":2}]}}");

    service.addDisk(tenantId, vm.getId(), disk(4096));

    assertEquals(1, disks().get(2).getSlot());
  }

  @Test
  void firstExtraDiskDoesNotTakeTheBootSlot() {
    vm.setSpec("{\"storage\":{\"disks\":[]}}");

    service.addDisk(tenantId, vm.getId(), disk(4096));

    assertEquals(1, disks().getFirst().getSlot());
  }

  @Test
  void diskOverTheGrantsLimitIsNotRecorded() {
    doThrow(new IllegalStateException("over")).when(quota).checkDiskFits(grant.getId(), 4096, null);
    String before = vm.getSpec();

    assertThrows(
        IllegalStateException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));

    assertEquals(before, vm.getSpec());
    verifyNoInteractions(workflow);
  }

  @Test
  void bootDiskCannotBeRemoved() {
    assertThrows(IllegalArgumentException.class, () -> service.removeDisk(tenantId, vm.getId(), 0));
    verify(vms, never()).save(any());
  }

  @Test
  void removedDiskStaysRecordedUntilTheWorkerHasRemovedIt() {
    service.removeDisk(tenantId, vm.getId(), 1);

    assertEquals(DeviceState.REMOVING, disks().get(1).getState());
  }

  @Test
  void fixedDiskOfAnAdoptedVmCannotBeRemovedAndItsSlotIsNotReused() {
    vm.setSpec(
        "{\"storage\":{\"disks\":[{\"sizeMb\":1,\"slot\":0,\"fixed\":true},"
            + "{\"sizeMb\":1,\"slot\":1,\"fixed\":true}]}}");

    assertThrows(IllegalStateException.class, () -> service.removeDisk(tenantId, vm.getId(), 1));
    verifyNoInteractions(workflow);

    service.addDisk(tenantId, vm.getId(), disk(4096));
    assertEquals(2, disks().get(2).getSlot());
  }

  @Test
  void removingAMissingDiskIsNotFound() {
    assertThrows(EntityNotFoundException.class, () -> service.removeDisk(tenantId, vm.getId(), 7));
  }

  @Test
  void onlyARunningOrStoppedVmCanBeChanged() {
    vm.setStatus(VmStatus.ERROR);

    assertThrows(
        IllegalStateException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));
    verifyNoInteractions(workflow);
  }

  @Test
  void busyVmIsRefused() {
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(anyList(), any()))
        .thenReturn(List.of(new JobEntity()));

    assertThrows(
        IllegalStateException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));
  }

  @Test
  void unfinishedChangeBlocksOthersButCanBeRemoved() {
    vm.setSpec(
        "{\"storage\":{\"disks\":[{\"sizeMb\":1,\"slot\":0},"
            + "{\"sizeMb\":1,\"slot\":1,\"state\":\"adding\"},{\"sizeMb\":1,\"slot\":2}]}}");

    assertThrows(IllegalStateException.class, () -> service.removeDisk(tenantId, vm.getId(), 2));
    service.removeDisk(tenantId, vm.getId(), 1);

    assertEquals(DeviceState.REMOVING, disks().get(1).getState());
  }

  @Test
  void specIsRestoredWhenNoJobCouldBeCreated() {
    when(workflow.changeDevice(any())).thenThrow(new RuntimeException("orchestrator down"));

    assertThrows(RuntimeException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));

    assertEquals(2, disks().size());
  }

  @Test
  void addedNetworkCardKeepsTheOneTheVmWasCreatedWith() {
    UUID subnetId = UUID.randomUUID();

    service.addNic(tenantId, vm.getId(), new VmNicAddRequest().subnetId(subnetId));

    assertEquals(2, nics().size());
    assertEquals(0, nics().get(0).getSlot());
    assertNull(nics().get(0).getState());
    NicSpec added = nics().get(1);
    assertEquals(1, added.getSlot());
    assertEquals(subnetId, added.getSubnetId());
    assertNotNull(added.getMacAddress());
    assertEquals(DeviceState.ADDING, added.getState());
    verify(vmsService).validatePlacement(any(), any(), any(), anyList());
  }

  @Test
  void onlyNetworkCardCannotBeRemoved() {
    assertThrows(IllegalArgumentException.class, () -> service.removeNic(tenantId, vm.getId(), 0));
    verifyNoInteractions(workflow);
  }

  private static VmDiskAddRequest disk(int sizeMb) {
    return new VmDiskAddRequest().sizeMb(sizeMb);
  }

  private List<DiskSpec> disks() {
    return objectMapper.readValue(vm.getSpec(), VmSpec.class).getStorage().getDisks();
  }

  private List<NicSpec> nics() {
    return objectMapper.readValue(vm.getSpec(), VmSpec.class).getNetwork().getNics();
  }

  @Test
  void aHeldDiskIsNotRecordedAndStartsNoJob() {
    service.setApprovals(ApprovalsForTests.holding());
    int before = disks().size();

    assertThrows(
        ApprovalsForTests.Held.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));

    assertEquals(before, disks().size());
    org.mockito.Mockito.verifyNoInteractions(workflow);
  }

  @Test
  void theGateSeesTheVmWithAndWithoutTheNewDisk() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    int before = disks().size();

    service.addDisk(tenantId, vm.getId(), disk(4096).approvalNote("logs"));

    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.VM_DISK_ADD, change.kind());
    assertEquals("logs", change.note());
    GovernedChange.VmChange size = change.vms().get(0);
    assertEquals(before, size.before().getStorage().getDisks().size());
    assertEquals(before + 1, size.after().getStorage().getDisks().size());
  }
}
