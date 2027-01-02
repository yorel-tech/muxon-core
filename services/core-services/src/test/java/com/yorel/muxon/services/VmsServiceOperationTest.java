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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmIsoDetachRequest;
import com.yorel.muxon.api.model.VmOperationResponse;
import com.yorel.muxon.api.model.VmUpdateRequest;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.customization.model.InstallSpec;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.moves.VmMoveJobs;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InOrder;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

/** What a caller needs to follow an operation and to show the VM. */
class VmsServiceOperationTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final VmRepository vms = mock(VmRepository.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);
  private final JobRepository jobs = mock(JobRepository.class);
  private final NodeRepository nodes = mock(NodeRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final LeaseService leases = mock(LeaseService.class);
  private final VmMoveJobs moves = mock(VmMoveJobs.class);
  private final AuditService audit = mock(AuditService.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmsService service = new VmsService();
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "vmRepository", vms);
    ReflectionTestUtils.setField(service, "vmWorkflowStub", workflow);
    ReflectionTestUtils.setField(service, "jobRepository", jobs);
    ReflectionTestUtils.setField(service, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(service, "vmRelatedDataService", mock(VmRelatedDataService.class));
    ReflectionTestUtils.setField(service, "nodeRepository", nodes);
    ReflectionTestUtils.setField(service, "leaseService", leases);
    ReflectionTestUtils.setField(service, "moveJobs", moves);
    ReflectionTestUtils.setField(service, "auditService", audit);
    ReflectionTestUtils.setField(service, "tenantDatacenterGrantRepository", grants);
    ReflectionTestUtils.setField(service, "idpUserRepository", mock(IdpUserRepository.class));
    ReflectionTestUtils.setField(service, "authorizationService", authorization);
    ReflectionTestUtils.setField(
        service, "infrastructureAccess", new InfrastructureAccess(authorization));
    vm.setId(UUID.randomUUID());
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setStatus(VmStatus.ACTIVE);
    vm.setPowerState(VmPowerState.ON);
    vm.setCreatedAt(Instant.now());
    vm.setUpdatedAt(Instant.now());
    when(vms.findByIdAndTenantId(vm.getId(), tenantId)).thenReturn(Optional.of(vm));
    when(workflow.detachIso(any()))
        .thenReturn(JobResponse.newBuilder().setJobId(jobId.toString()).build());
  }

  @Test
  void aDeletedVmCannotBeDeletedAgain() {
    vm.setStatus(VmStatus.DELETED);

    assertThrows(IllegalStateException.class, () -> service.deleteVm(tenantId, vm.getId()));

    verifyNoInteractions(workflow);
  }

  @Test
  void operationIdIsTheJob() {
    vm.setInstall(installFrom(UUID.randomUUID()));

    VmOperationResponse response = ejectInstallIso();

    assertEquals(jobId, response.getOperationId());
  }

  @Test
  void installIsoStaysRecordedUntilTheWorkerHasEjectedIt() {
    UUID isoId = UUID.randomUUID();
    vm.setInstall(installFrom(isoId));

    ejectInstallIso();

    verify(vms, never()).save(any());
    assertEquals(isoId, service.getVm(tenantId, vm.getId()).getInstallIsoContentItemId());
  }

  @Test
  void ejectingWithoutAnInstallIsoIsRefused() {
    assertThrows(IllegalArgumentException.class, this::ejectInstallIso);

    verifyNoInteractions(workflow);
  }

  @Test
  void anExpiredVmIsNotStartedRestartedOrResumed() {
    doThrow(new ActionNotAllowedException("expired")).when(leases).requireNotExpired(vm);

    assertThrows(ActionNotAllowedException.class, () -> service.restartVm(tenantId, vm.getId()));
    vm.setStatus(VmStatus.STOPPED);
    assertThrows(ActionNotAllowedException.class, () -> service.startVm(tenantId, vm.getId()));
    vm.setStatus(VmStatus.SUSPENDED);
    assertThrows(ActionNotAllowedException.class, () -> service.resumeVm(tenantId, vm.getId()));

    verifyNoInteractions(workflow);
  }

  @Test
  void nothingChangesAVmWhoseDisksAreBeingCopied() {
    vm.setInstall(installFrom(UUID.randomUUID()));
    for (JobType type : List.of(JobType.VM_BACKUP, JobType.VM_RESTORE)) {
      JobEntity job = new JobEntity();
      job.setJobType(type);
      when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
          .thenReturn(List.of(job));

      assertThrows(IllegalStateException.class, () -> service.deleteVm(tenantId, vm.getId()));
      assertThrows(IllegalStateException.class, () -> service.stopVm(tenantId, vm.getId()));
      assertThrows(IllegalStateException.class, () -> service.restartVm(tenantId, vm.getId()));
      assertThrows(IllegalStateException.class, this::ejectInstallIso);
    }
    verifyNoInteractions(workflow);
  }

  @Test
  void refusesWhatTheBlueprintOfTheVmClosed() {
    vm.setInstall(installFrom(UUID.randomUUID()));
    service.setActions(
        VmActionPoliciesForTests.closing(
            vm.getId(), VmAction.DELETE, VmAction.ISO, VmAction.PUBLISH_TEMPLATE));

    assertThrows(VmActionClosedException.class, () -> service.deleteVm(tenantId, vm.getId()));
    assertThrows(VmActionClosedException.class, this::ejectInstallIso);
    verifyNoInteractions(workflow);

    // Nobody has a use for a VM that could not be created.
    when(workflow.deleteVM(any()))
        .thenReturn(JobResponse.newBuilder().setJobId(jobId.toString()).build());
    vm.setStatus(VmStatus.ERROR);
    service.deleteVm(tenantId, vm.getId());
    verify(workflow).deleteVM(any());
  }

  @Test
  void vmShowsItsStoredSize() {
    vm.setSpec("{\"compute\":{\"cpus\":4,\"memorySizeMb\":8192}}");

    Vm shown = service.getVm(tenantId, vm.getId());

    assertEquals(4, shown.getSpec().getCompute().getCpus());
    assertEquals(8192, shown.getSpec().getCompute().getMemorySizeMb());
  }

  @Test
  void tenantUserDoesNotSeeWhereTheVmRuns() {
    placeOnNode();
    signIn(false);

    assertHidesInfrastructure(service.getVm(tenantId, vm.getId()));
    assertHidesInfrastructure(listedVm());
  }

  @Test
  void systemAdministratorSeesWhereTheVmRuns() {
    placeOnNode();
    signIn(true);

    for (Vm shown : List.of(service.getVm(tenantId, vm.getId()), listedVm())) {
      assertEquals("proxmox1", shown.getNodeName());
      assertEquals("102", shown.getExternalId());
      assertEquals(vm.getNodeId(), shown.getNodeId());
      assertEquals(vm.getProviderId(), shown.getProviderId());
    }
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  private void placeOnNode() {
    vm.setNodeId(UUID.randomUUID());
    vm.setProviderId(UUID.randomUUID());
    vm.setExternalId("102");
    NodeEntity node = new NodeEntity();
    node.setName("proxmox1");
    when(nodes.findById(vm.getNodeId())).thenReturn(Optional.of(node));
    when(vms.findAllByTenantId(eq(tenantId), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(vm)));
  }

  private void signIn(boolean mayReadNodes) {
    UserPrincipal user = new UserPrincipal("user", "user", List.of());
    SecurityContextHolder.getContext()
        .setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
    when(authorization.isAllowed(user, Permission.NODE_READ.getAction(), Scope.SYSTEM, null))
        .thenReturn(mayReadNodes);
  }

  private Vm listedVm() {
    return service.listVms(tenantId, 1, 20, null, null, null, null, null).getItems().get(0);
  }

  private static void assertHidesInfrastructure(Vm shown) {
    assertNull(shown.getProviderId());
    assertNull(shown.getNodeId());
    assertNull(shown.getNodeName());
    assertNull(shown.getExternalId());
  }

  private VmOperationResponse ejectInstallIso() {
    return service.detachVmIso(
        tenantId, vm.getId(), new VmIsoDetachRequest().deviceName(InstallSpec.DEVICE_NAME));
  }

  private String installFrom(UUID isoId) {
    return objectMapper.writeValueAsString(new InstallSpec(isoId, null));
  }

  private static JobResponse job(UUID id) {
    return JobResponse.newBuilder().setJobId(id.toString()).build();
  }

  @Test
  void stopRestartAndDeleteCancelAMoveAndAreCarriedOut() {
    when(moves.isMoving(vm.getId())).thenReturn(true);
    when(workflow.powerOffVM(any())).thenReturn(job(jobId));
    when(workflow.restartVM(any())).thenReturn(job(jobId));
    when(workflow.deleteVM(any())).thenReturn(job(jobId));

    service.stopVm(tenantId, vm.getId());
    service.restartVm(tenantId, vm.getId());
    verify(moves, times(2)).makeWay(vm.getId());
    service.deleteVm(tenantId, vm.getId());
    verify(moves).giveUp(vm.getId());
  }

  @Test
  void nothingElseChangesAVmThatIsBeingMoved() {
    vm.setInstall(installFrom(UUID.randomUUID()));
    when(moves.isMoving(vm.getId())).thenReturn(true);

    for (Executable change :
        List.<Executable>of(
            () -> service.suspendVm(tenantId, vm.getId()),
            this::ejectInstallIso,
            () ->
                service.patchVm(
                    tenantId, vm.getId(), new VmUpdateRequest().moveWhileRunning(false)))) {
      IllegalStateException refused = assertThrows(IllegalStateException.class, change);
      assertEquals(true, refused.getMessage().contains("being moved"));
    }
    verifyNoInteractions(workflow);
  }

  @Test
  void aStartIsQueuedAfterTheWaitingMove() {
    vm.setStatus(VmStatus.STOPPED);
    when(moves.isMoving(vm.getId())).thenReturn(true);
    when(workflow.powerOnVM(any())).thenReturn(job(jobId));

    service.startVm(tenantId, vm.getId());

    InOrder order = inOrder(moves, workflow);
    order.verify(moves).startWaiting(vm.getId());
    order.verify(workflow).powerOnVM(any());
  }

  @Test
  void theMarkIsStoredShownAndAudited() {
    vm.setName("web");
    when(vms.save(vm)).thenReturn(vm);
    assertEquals(true, service.getVm(tenantId, vm.getId()).getMoveWhileRunning());

    Vm shown = service.patchVm(tenantId, vm.getId(), new VmUpdateRequest().moveWhileRunning(false));
    assertEquals(false, shown.getMoveWhileRunning());
    service.patchVm(tenantId, vm.getId(), new VmUpdateRequest().moveWhileRunning(false));
    service.patchVm(tenantId, vm.getId(), new VmUpdateRequest().description("other"));

    assertEquals(false, vm.isMoveWhileRunning());
    verify(audit, times(1))
        .logAction(eq("vm:move-while-running"), any(), any(), eq(vm.getId()), any());
  }

  @Test
  void theMarkNeedsTheRightToManageTheVm() {
    signIn(false);

    assertThrows(
        AccessDeniedException.class,
        () -> service.patchVm(tenantId, vm.getId(), new VmUpdateRequest().moveWhileRunning(false)));
    assertEquals(true, vm.isMoveWhileRunning());
  }

  @Test
  void aVmWithDevicesCannotBeMadeToMoveWhileItRuns() {
    vm.setSpec("{\"devices\":[{\"type\":\"gpu\",\"count\":1}]}");

    assertEquals(false, service.getVm(tenantId, vm.getId()).getMoveWhileRunning());
    assertThrows(
        IllegalStateException.class,
        () -> service.patchVm(tenantId, vm.getId(), new VmUpdateRequest().moveWhileRunning(true)));
  }

  @Test
  void aVmWithDevicesIsNotSuspended() {
    vm.setSpec("{\"devices\":[{\"type\":\"gpu\",\"count\":1}]}");

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> service.suspendVm(tenantId, vm.getId()));

    assertEquals(true, refused.getMessage().contains("such as a GPU"));
    verifyNoInteractions(workflow);
  }
}
