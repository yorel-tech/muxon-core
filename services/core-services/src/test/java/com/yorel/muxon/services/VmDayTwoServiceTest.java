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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmDiskResize;
import com.yorel.muxon.api.model.VmResizeRequest;
import com.yorel.muxon.api.model.VmSnapshotCreateRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.model.VmSnapshotStatus;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.Refusal;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.ResizeVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMSnapshotRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class VmDayTwoServiceTest {

  private static final String SPEC =
      "{\"compute\":{\"cpus\":2,\"memorySizeMb\":2048},"
          + "\"storage\":{\"disks\":[{\"sizeMb\":10240},{\"sizeMb\":20480,\"slot\":3}]}}";

  private final VmRepository vms = mock(VmRepository.class);
  private final VmSnapshotRepository snapshots = mock(VmSnapshotRepository.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final VmEntity vm = new VmEntity();
  private VmDayTwoService service;

  @BeforeEach
  void setUp() {
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
    service =
        new VmDayTwoService(vms, snapshots, jobs, quota, workflow, objectMapper, transactions);
    vm.setId(UUID.randomUUID());
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setExternalId("101");
    vm.setSpec(SPEC);
    vm.setStatus(VmStatus.STOPPED);
    when(vms.findByIdAndTenantId(vm.getId(), tenantId)).thenReturn(Optional.of(vm));
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(snapshots.save(any()))
        .thenAnswer(
            call -> {
              VmSnapshotEntity saved = call.getArgument(0);
              if (saved.getId() == null) {
                saved.setId(UUID.randomUUID());
              }
              return saved;
            });
    JobResponse job = JobResponse.newBuilder().setJobId(jobId.toString()).build();
    when(workflow.resizeVM(any())).thenReturn(job);
    when(workflow.createVMSnapshot(any())).thenReturn(job);
    when(workflow.deleteVMSnapshot(any())).thenReturn(job);
    when(workflow.revertVMSnapshot(any())).thenReturn(job);
  }

  @Test
  void resizeSendsOnlyWhatChangesAndReservesIt() {
    var response =
        service.resize(
            tenantId,
            vm.getId(),
            new VmResizeRequest()
                .cpus(4)
                .memorySizeMb(2048)
                .disks(List.of(disk(0, 10240), disk(3, 30720))));

    assertEquals(jobId, response.getOperationId());
    ArgumentCaptor<ResizeVMRequest> sent = ArgumentCaptor.forClass(ResizeVMRequest.class);
    verify(workflow).resizeVM(sent.capture());
    assertEquals(4, sent.getValue().getCpus());
    assertEquals(0, sent.getValue().getMemoryMb());
    assertEquals(Map.of(3, 30720L), sent.getValue().getDiskSizesMbMap());
    var reserved = objectMapper.readTree(vm.getReservedSpec());
    assertEquals(4, reserved.path("compute").path("cpus").asInt());
    assertEquals(30720, reserved.path("storage").path("disks").path(1).path("sizeMb").asInt());
    // The stored size only changes once the hypervisor reports it.
    assertEquals(SPEC, vm.getSpec());
  }

  @Test
  void refusesWhatTheBlueprintOfTheVmClosed() {
    service.setActions(
        VmActionPoliciesForTests.closing(vm.getId(), VmAction.RESIZE, VmAction.SNAPSHOTS));
    UUID snapshotId = UUID.randomUUID();

    for (Executable change :
        List.<Executable>of(
            () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(4)),
            () -> service.createSnapshot(tenantId, vm.getId(), named("a")),
            () -> service.deleteSnapshot(tenantId, vm.getId(), snapshotId),
            () -> service.revertSnapshot(tenantId, vm.getId(), snapshotId))) {
      assertThrows(VmActionClosedException.class, change);
    }
    verifyNoInteractions(workflow);
  }

  @Test
  void shrinkingKeepsTheOldSizeReserved() {
    service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(1).memorySizeMb(1024));

    var reserved = objectMapper.readTree(vm.getReservedSpec()).path("compute");
    assertEquals(2, reserved.path("cpus").asInt());
    assertEquals(2048, reserved.path("memorySizeMb").asInt());
  }

  @Test
  void runningVmCanGrowDisksButNotChangeCpus() {
    vm.setStatus(VmStatus.ACTIVE);

    assertThrows(
        IllegalStateException.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(4)));
    service.resize(tenantId, vm.getId(), new VmResizeRequest().disks(List.of(disk(0, 20480))));

    verify(workflow).resizeVM(any());
  }

  @Test
  void fixedDiskOfAnAdoptedVmCannotGrow() {
    vm.setSpec(
        "{\"compute\":{\"cpus\":2,\"memorySizeMb\":2048},"
            + "\"storage\":{\"disks\":[{\"sizeMb\":1024,\"slot\":0,\"fixed\":true}]}}");

    assertThrows(
        IllegalStateException.class,
        () ->
            service.resize(
                tenantId, vm.getId(), new VmResizeRequest().disks(List.of(disk(0, 2048)))));

    verify(workflow, never()).resizeVM(any());
  }

  @Test
  void resizeRefusesWhatCannotBeDone() {
    for (VmResizeRequest request :
        List.of(
            new VmResizeRequest().disks(List.of(disk(0, 5120))),
            new VmResizeRequest().disks(List.of(disk(1, 40960))),
            new VmResizeRequest().cpus(2).memorySizeMb(2048),
            new VmResizeRequest())) {
      assertThrows(
          IllegalArgumentException.class, () -> service.resize(tenantId, vm.getId(), request));
    }
    verify(workflow, never()).resizeVM(any());
    assertNull(vm.getReservedSpec());
  }

  @Test
  void resizeOverTheGrantLimitStartsNoJob() {
    doThrow(new QuotaExceededException(Map.of("maxCpus", "too many")))
        .when(quota)
        .checkChangeFits(any(), any(), any());

    assertThrows(
        QuotaExceededException.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(64)));
    verify(workflow, never()).resizeVM(any());
  }

  @Test
  void busyVmAndPendingDeviceChangeAreRefused() {
    VmResizeRequest request = new VmResizeRequest().cpus(4);
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(new JobEntity()));
    assertThrows(IllegalStateException.class, () -> service.resize(tenantId, vm.getId(), request));

    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of());
    vm.setSpec(SPEC.replace("\"slot\":3", "\"slot\":3,\"state\":\"adding\""));
    assertThrows(IllegalStateException.class, () -> service.resize(tenantId, vm.getId(), request));
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("a")));
  }

  @Test
  void reservationWithoutAJobExpires() {
    vm.setReservedSpec(SPEC);
    vm.setUpdatedAt(Instant.now());
    assertThrows(
        IllegalStateException.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(4)));

    vm.setUpdatedAt(Instant.now().minusSeconds(3600));
    service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(4));
  }

  @Test
  void failedDispatchReleasesTheReservation() {
    when(workflow.resizeVM(any())).thenThrow(new IllegalStateException("orchestrator down"));

    assertThrows(
        IllegalStateException.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(4)));
    assertNull(vm.getReservedSpec());
  }

  @Test
  void anotherTenantsVmIsNotFound() {
    assertThrows(
        EntityNotFoundException.class, () -> service.listSnapshots(UUID.randomUUID(), vm.getId()));
  }

  @Test
  void snapshotRecordsWhatTheVmWas() {
    vm.setStatus(VmStatus.ACTIVE);

    service.createSnapshot(tenantId, vm.getId(), named(" before upgrade ").includeMemory(true));

    ArgumentCaptor<VmSnapshotEntity> saved = ArgumentCaptor.forClass(VmSnapshotEntity.class);
    verify(snapshots).save(saved.capture());
    assertEquals("before upgrade", saved.getValue().getName());
    assertEquals(VmSnapshotStatus.CREATING, saved.getValue().getStatus());
    assertEquals(SPEC, saved.getValue().getVmSpec());
    ArgumentCaptor<VMSnapshotRequest> sent = ArgumentCaptor.forClass(VMSnapshotRequest.class);
    verify(workflow).createVMSnapshot(sent.capture());
    assertEquals(saved.getValue().getId().toString(), sent.getValue().getSnapshotId());
  }

  @Test
  void snapshotRules() {
    // Memory of a stopped VM.
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("a").includeMemory(true)));
    vm.setCustomizationSeedPath("/seeds/vm.iso");
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("a")));
    vm.setCustomizationSeedPath(null);
    when(snapshots.existsByVmIdAndName(vm.getId(), "a")).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("a")));
    when(snapshots.countByVmId(vm.getId())).thenReturn((long) VmDayTwoService.MAX_SNAPSHOTS);
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("b")));
    verify(workflow, never()).createVMSnapshot(any());
  }

  @Test
  void revertChecksQuotaAndOnlyUsesAnAvailableSnapshot() {
    VmSnapshotEntity snapshot = snapshot(VmSnapshotStatus.ERROR);
    assertThrows(
        IllegalStateException.class,
        () -> service.revertSnapshot(tenantId, vm.getId(), snapshot.getId()));

    snapshot.setStatus(VmSnapshotStatus.AVAILABLE);
    service.revertSnapshot(tenantId, vm.getId(), snapshot.getId());

    assertEquals(VmSnapshotStatus.REVERTING, snapshot.getStatus());
    verify(quota).checkChangeFits(any(), any(), any());
  }

  @Test
  void failedDeleteDispatchKeepsTheSnapshotAsItWas() {
    VmSnapshotEntity snapshot = snapshot(VmSnapshotStatus.ERROR);
    when(snapshots.findById(snapshot.getId())).thenReturn(Optional.of(snapshot));
    when(workflow.deleteVMSnapshot(any())).thenThrow(new IllegalStateException("down"));

    assertThrows(
        IllegalStateException.class,
        () -> service.deleteSnapshot(tenantId, vm.getId(), snapshot.getId()));

    assertEquals(VmSnapshotStatus.ERROR, snapshot.getStatus());
  }

  private VmSnapshotEntity snapshot(VmSnapshotStatus status) {
    VmSnapshotEntity snapshot = new VmSnapshotEntity();
    snapshot.setId(UUID.randomUUID());
    snapshot.setVmId(vm.getId());
    snapshot.setName("s");
    snapshot.setStatus(status);
    snapshot.setVmSpec(SPEC);
    when(snapshots.findByIdAndVmId(snapshot.getId(), vm.getId())).thenReturn(Optional.of(snapshot));
    return snapshot;
  }

  private static VmSnapshotCreateRequest named(String name) {
    return new VmSnapshotCreateRequest().name(name);
  }

  private static VmDiskResize disk(int slot, int sizeMb) {
    return new VmDiskResize().slot(slot).sizeMb(sizeMb);
  }

  @Test
  void aHeldResizeReservesNothingAndStartsNoJob() {
    service.setApprovals(ApprovalsForTests.holding());

    assertThrows(
        ApprovalsForTests.Held.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(8)));

    assertNull(vm.getReservedSpec());
    verify(workflow, never()).resizeVM(any());
  }

  @Test
  void theGateGetsTheSizeBeforeAndAfterAResize() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());

    service.resize(tenantId, vm.getId(), new VmResizeRequest().cpus(8).approvalNote("busy"));

    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.VM_RESIZE, change.kind());
    assertEquals(vm.getId(), change.targetId());
    assertEquals("busy", change.note());
    GovernedChange.VmChange size = change.vms().get(0);
    assertEquals(
        objectMapper.readTree(SPEC).at("/compute/cpus").asInt(),
        size.before().getCompute().getCpus());
    assertEquals(8, size.after().getCompute().getCpus());
  }

  @Test
  void aSnapshotOfAVmWithDevicesHasNoMemory() {
    vm.setStatus(VmStatus.ACTIVE);
    vm.setSpec("{\"devices\":[{\"type\":\"gpu\"}]}");

    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("a").includeMemory(true)));
    verify(workflow, never()).createVMSnapshot(any());
  }

  @Test
  void aSizeWithoutRoomOnTheServerIsNotReserved() {
    VmPlacement placement = mock(VmPlacement.class);
    org.mockito.Mockito.doThrow(
            new NoNodeFitsException(
                new Refusal(
                    "web", Map.of("pve1", List.of(new Refusal.Broken(Refusal.Rule.MEMORY, null))))))
        .when(placement)
        .checkSize(any(), any(), any());
    service.setPlacement(placement);

    assertThrows(
        NoNodeFitsException.class,
        () -> service.resize(tenantId, vm.getId(), new VmResizeRequest().memorySizeMb(4096)));
    assertNull(vm.getReservedSpec());
    verifyNoInteractions(workflow);
  }

  @Test
  void aSmallerVmLowersItsGuarantee() {
    var spec =
        (tools.jackson.databind.node.ObjectNode)
            objectMapper.readTree(
                "{\"compute\":{\"cpus\":4,\"memorySizeMb\":4096,"
                    + "\"guaranteedCpus\":4,\"guaranteedMemoryMb\":1024}}");
    var before = spec.deepCopy();
    VmSpecs.applyResize(spec, 2, 2048, Map.of());

    assertEquals(2, spec.path("compute").path("guaranteedCpus").asInt());
    assertEquals(1024, spec.path("compute").path("guaranteedMemoryMb").asInt());
    // While it changes, it keeps what it had.
    assertEquals(4, VmSpecs.largest(before, spec).path("compute").path("guaranteedCpus").asInt());
  }

  @Test
  void aGuaranteeIsKeptWithTheVmAndNeedsNoJob() {
    service.changeGuarantee(tenantId, vm.getId(), 1.5, 1024L);
    var compute = objectMapper.readTree(vm.getSpec()).path("compute");
    assertEquals(1.5, compute.path("guaranteedCpus").asDouble());
    assertEquals(1024, compute.path("guaranteedMemoryMb").asInt());

    service.changeGuarantee(tenantId, vm.getId(), null, 0L);
    compute = objectMapper.readTree(vm.getSpec()).path("compute");
    assertTrue(compute.path("guaranteedCpus").isMissingNode());
    assertEquals(0, compute.path("guaranteedMemoryMb").asInt(-1));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.changeGuarantee(tenantId, vm.getId(), 2.1, null));
    vm.setStatus(VmStatus.PENDING);
    assertThrows(
        IllegalStateException.class,
        () -> service.changeGuarantee(tenantId, vm.getId(), 1.0, null));
    verifyNoInteractions(workflow);
  }

  @Test
  void aRevertKeepsTheDevicesAndRefusesASnapshotWithMemory() {
    VmSnapshotEntity snapshot = snapshot(VmSnapshotStatus.AVAILABLE);
    ObjectNode spec = (ObjectNode) new ObjectMapper().readTree(vm.getSpec());
    spec.putArray("devices").addObject().put("type", "dongle").put("count", 1);
    vm.setSpec(spec.toString());
    snapshot.setIncludeMemory(true);
    assertThrows(
        IllegalStateException.class,
        () -> service.revertSnapshot(tenantId, vm.getId(), snapshot.getId()));
    assertEquals(VmSnapshotStatus.AVAILABLE, snapshot.getStatus());

    snapshot.setIncludeMemory(false);
    service.revertSnapshot(tenantId, vm.getId(), snapshot.getId());
    ArgumentCaptor<VmSpec> next = ArgumentCaptor.forClass(VmSpec.class);
    verify(quota).checkChangeFits(any(), any(), next.capture());
    assertEquals("dongle", next.getValue().getDevices().getFirst().getType());
  }

  @Test
  void waitsWhileADeviceIsAddedOrRemoved() {
    VmSnapshotEntity snapshot = snapshot(VmSnapshotStatus.AVAILABLE);
    VmPlacement placement = mock(VmPlacement.class);
    doThrow(new IllegalStateException("changing"))
        .when(placement)
        .requireNoDeviceChange(vm.getId());
    service.setPlacement(placement);

    assertThrows(
        IllegalStateException.class,
        () -> service.revertSnapshot(tenantId, vm.getId(), snapshot.getId()));
    assertThrows(
        IllegalStateException.class,
        () -> service.createSnapshot(tenantId, vm.getId(), named("b")));
  }
}
