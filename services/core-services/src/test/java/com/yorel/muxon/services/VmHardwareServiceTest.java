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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.DeviceState;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmDeviceAddRequest;
import com.yorel.muxon.api.model.VmDiskAddRequest;
import com.yorel.muxon.api.model.VmNicAddRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.DeviceNeed;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore.VmDevice;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.events.VmChangedEvent;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.moves.VmMoveJobs;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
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
  private final VmPlacement placement = mock(VmPlacement.class);
  private final VmMoveJobs moveJobs = mock(VmMoveJobs.class);
  private final AuditService audit = mock(AuditService.class);
  private final ApplicationEventPublisher published = mock(ApplicationEventPublisher.class);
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
    ReflectionTestUtils.setField(service, "moveJobs", moveJobs);
    ReflectionTestUtils.setField(service, "auditService", audit);
    ReflectionTestUtils.setField(service, "idpUserRepository", mock(IdpUserRepository.class));
    ReflectionTestUtils.setField(service, "eventPublisher", published);
    service.setPlacement(placement);
    grant.setDatacenter(new DatacenterEntity());
    grant.getDatacenter().setId(UUID.randomUUID());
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

  // Devices of the server

  @Test
  void nothingChangesWhileTheVmIsMoved() {
    has(true, null);
    offersDongles();
    when(moveJobs.isMoving(vm.getId())).thenReturn(true);

    for (Executable change :
        List.<Executable>of(
            () -> service.addDevice(tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle")),
            () -> service.removeDevice(tenantId, vm.getId(), 0))) {
      IllegalStateException refused = assertThrows(IllegalStateException.class, change);
      assertTrue(refused.getMessage().contains("being moved"), refused.getMessage());
    }
    verify(placement, never()).reserve(any(), any());
    verify(placement, never()).removing(any(), anyInt());
  }

  private static final HeldDevice PICKED = new HeldDevice(UUID.randomUUID(), "usb:dongle-a", null);

  private void has(boolean usb, String state) {
    when(placement.devicesOf(vm.getId()))
        .thenReturn(
            List.of(
                new VmDevice(
                    vm.getId(),
                    0,
                    PICKED.typeId(),
                    usb ? "dongle" : "gpu",
                    usb,
                    null,
                    null,
                    state,
                    0)));
  }

  private void offersDongles() {
    when(placement.requireDevice(grant.getDatacenter().getId(), vm.getId(), "dongle", true))
        .thenReturn(new DeviceNeed(PICKED.typeId(), "dongle", List.of("usb:dongle-a"), 1));
    when(placement.pickDevice(any(), any())).thenReturn(PICKED);
    when(placement.specDevices(vm.getId()))
        .thenReturn(List.of(new DeviceRequest().type("dongle").count(1)));
    when(placement.reserve(vm.getId(), PICKED))
        .thenAnswer(
            call -> {
              has(true, "ADDING");
              return 0;
            });
  }

  private List<DeviceRequest> specDevices() {
    return objectMapper.readValue(vm.getSpec(), VmSpec.class).getDevices();
  }

  @Test
  void aNewDeviceBelongsToTheVmFromTheRequestOn() {
    offersDongles();

    service.addDevice(tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle"));

    assertEquals(List.of(new DeviceRequest().type("dongle").count(1)), specDevices());
    var order = org.mockito.Mockito.inOrder(quota, placement, workflow, audit);
    order.verify(quota).checkDeviceFits(grant.getId(), "dongle");
    order.verify(placement).pickDevice(any(), any());
    order.verify(placement).reserve(vm.getId(), PICKED);
    ArgumentCaptor<ChangeVMDeviceRequest> sent =
        ArgumentCaptor.forClass(ChangeVMDeviceRequest.class);
    order.verify(workflow).changeDevice(sent.capture());
    assertEquals("device", sent.getValue().getDeviceKind());
    order
        .verify(audit)
        .logAction(
            eq("vm:device_add"),
            any(),
            any(),
            eq(vm.getId()),
            eq(Map.of("type", "dongle", "slot", 0)));
    verify(published).publishEvent(any(VmChangedEvent.class));
  }

  @Test
  void aDeviceThatIsRefusedOrHeldIsNotReserved() {
    offersDongles();
    String before = vm.getSpec();
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    service.addDevice(
        tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle").approvalNote("CAD"));
    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.VM_DEVICE_ADD, change.kind());
    assertEquals("CAD", change.note());
    assertEquals(
        List.of(new DeviceRequest().type("dongle").count(1)),
        change.vms().getFirst().after().getDevices());

    org.mockito.Mockito.clearInvocations(placement, workflow);
    vm.setSpec(before);
    when(placement.devicesOf(vm.getId())).thenReturn(List.of());
    VmDeviceAddRequest request = new VmDeviceAddRequest().type("dongle");
    service.setApprovals(ApprovalsForTests.holding());
    assertThrows(
        ApprovalsForTests.Held.class, () -> service.addDevice(tenantId, vm.getId(), request));
    org.mockito.Mockito.doThrow(new QuotaExceededException(Map.of("devices.dongle", "none")))
        .when(quota)
        .checkDeviceFits(any(), any());
    assertThrows(
        QuotaExceededException.class, () -> service.addDevice(tenantId, vm.getId(), request));

    verify(placement, never()).reserve(any(), any());
    verifyNoInteractions(workflow);
    assertEquals(before, vm.getSpec());
  }

  @Test
  void aGpuIsOnlyRemovedFromAStoppedVm() {
    has(false, null);
    assertThrows(IllegalStateException.class, () -> service.removeDevice(tenantId, vm.getId(), 0));
    verify(placement, never()).removing(any(), org.mockito.ArgumentMatchers.anyInt());

    vm.setStatus(VmStatus.STOPPED);
    service.removeDevice(tenantId, vm.getId(), 0);
    verify(placement).removing(vm.getId(), 0);
    assertThrows(
        EntityNotFoundException.class, () -> service.removeDevice(tenantId, vm.getId(), 5));
  }

  @Test
  void aDeviceThatChangesBlocksOthersButCanBeRemoved() {
    has(true, "ADDING");

    assertThrows(
        IllegalStateException.class, () -> service.addDisk(tenantId, vm.getId(), disk(4096)));
    assertThrows(
        IllegalStateException.class,
        () -> service.addDevice(tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle")));
    service.removeDevice(tenantId, vm.getId(), 0);
    verify(placement).removing(vm.getId(), 0);
  }

  @Test
  void aDeviceIsFreeAgainWhenNoJobStarts() {
    offersDongles();
    when(workflow.changeDevice(any())).thenThrow(new IllegalStateException("down"));

    assertThrows(
        IllegalStateException.class,
        () -> service.addDevice(tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle")));
    verify(placement).finish(vm.getId(), 0, false, null);

    has(true, null);
    assertThrows(IllegalStateException.class, () -> service.removeDevice(tenantId, vm.getId(), 0));
    verify(placement).finish(vm.getId(), 0, true, null);
    verifyNoInteractions(audit);
  }

  @Test
  void aBlueprintCanCloseDevices() {
    service.setActions(VmActionPoliciesForTests.closing(vm.getId(), VmAction.DEVICES));
    assertThrows(
        VmActionClosedException.class,
        () -> service.addDevice(tenantId, vm.getId(), new VmDeviceAddRequest().type("dongle")));
    assertThrows(
        VmActionClosedException.class, () -> service.removeDevice(tenantId, vm.getId(), 0));
  }
}
