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
package com.yorel.muxon.controllers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.JobQueryServiceGrpc.JobQueryServiceBlockingStub;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.ListJobsRequest;
import com.yorel.muxon.grpc.workflow.v1.ListJobsResponse;
import com.yorel.muxon.services.InfrastructureAccess;
import com.yorel.muxon.services.OperationErrorText;
import com.yorel.muxon.services.OperationErrorTextTest;
import com.yorel.muxon.services.task.JobTargetNameService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class JobsControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID VM = UUID.randomUUID();
  private static final UUID DELETED_PROVIDER = UUID.randomUUID();

  private final JobQueryServiceBlockingStub stub = mock(JobQueryServiceBlockingStub.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final InfrastructureAccess infrastructure = mock(InfrastructureAccess.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final JobsController controller = new JobsController();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(controller, "jobQueryStub", stub);
    ReflectionTestUtils.setField(controller, "moves", moves);
    ReflectionTestUtils.setField(
        controller, "operationErrorText", new OperationErrorText(infrastructure));
    ReflectionTestUtils.setField(
        controller,
        "jobTargetNameService",
        new JobTargetNameService(
            vms,
            mock(ProviderRepository.class),
            mock(ContentLibraryRepository.class),
            mock(ContentItemRepository.class)));
    VmEntity vm = mock(VmEntity.class);
    when(vm.getId()).thenReturn(VM);
    when(vm.getName()).thenReturn("web-01");
    when(vms.findAllById(any())).thenReturn(List.of(vm));
    when(stub.listJobs(any()))
        .thenReturn(
            ListJobsResponse.newBuilder()
                .addJobs(
                    job("VM", VM, "VM_START")
                        .setProgressPercentage(100)
                        .setStartedAt("2026-12-23T10:00:00Z")
                        .setCompletedAt("2026-12-23T10:00:05Z"))
                .addJobs(job("PROVIDER", DELETED_PROVIDER, "PROVIDER_SYNC"))
                .setTotal(2)
                .build());
  }

  @Test
  void theJobOfAMoveIsNotEndedWhileTheHypervisorWorksOn() {
    UUID job = UUID.randomUUID();
    when(moves.runningOfJob(job)).thenReturn(Optional.of(mock(VmMove.class)));

    assertEquals(409, controller.cancelJob(job, null).getStatusCode().value());
    verify(stub, never()).cancelJob(any());
  }

  @Test
  void jobsCarryTheirTypeTargetNameAndTimes() {
    List<Map<String, Object>> jobs = jobs(controller.listJobs(null, null, null, 0, 20).getBody());

    assertEquals("VM_START", jobs.get(0).get("jobType"));
    assertEquals("web-01", jobs.get(0).get("entityName"));
    assertEquals("2026-12-23T10:00:00Z", jobs.get(0).get("startedAt"));
    assertEquals("2026-12-23T10:00:05Z", jobs.get(0).get("completedAt"));

    assertEquals(100, jobs.get(0).get("progressPercentage"));

    assertNull(jobs.get(1).get("currentStep"));
    assertNull(jobs.get(1).get("entityName"));
    assertNull(jobs.get(1).get("startedAt"));
    assertNull(jobs.get(1).get("completedAt"));
  }

  @Test
  void tenantListAsksForThatTenantOnly() {
    controller.listTenantJobs(TENANT, VM, "FAILED", 1, 50);

    ArgumentCaptor<ListJobsRequest> request = ArgumentCaptor.forClass(ListJobsRequest.class);
    verify(stub).listJobs(request.capture());
    assertEquals(TENANT.toString(), request.getValue().getTenantId());
    assertEquals(VM.toString(), request.getValue().getEntityId());
    assertEquals("FAILED", request.getValue().getStatus());
    assertEquals(1, request.getValue().getPage());
    assertEquals(50, request.getValue().getSize());
  }

  @Test
  void onlySystemAdministratorsGetTheHypervisorsOwnError() {
    String error = "Proxmox API 500 for /nodes/proxmox1/qemu/102: disk error";
    when(stub.getJob(any()))
        .thenReturn(job("VM", VM, "VM_START").setStatus("FAILED").setErrorMessage(error).build());

    assertEquals(OperationErrorTextTest.UNKNOWN, shownError());

    when(infrastructure.isAllowed()).thenReturn(true);
    assertEquals(error, shownError());
  }

  private Object shownError() {
    return ((Map<?, ?>) controller.getTenantJob(TENANT, UUID.randomUUID()).getBody())
        .get("errorMessage");
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> jobs(Object body) {
    return (List<Map<String, Object>>) ((Map<String, Object>) body).get("jobs");
  }

  private static JobResponse.Builder job(String entityType, UUID entityId, String jobType) {
    return JobResponse.newBuilder()
        .setJobId(UUID.randomUUID().toString())
        .setJobType(jobType)
        .setStatus("COMPLETED")
        .setEntityType(entityType)
        .setEntityId(entityId.toString());
  }
}
