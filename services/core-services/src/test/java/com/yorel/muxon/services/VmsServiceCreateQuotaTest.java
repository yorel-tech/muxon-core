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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/** VM create: the limit check, the insert and the dispatch, in order. */
class VmsServiceCreateQuotaTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();

  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final ComputeProfileService profiles = mock(ComputeProfileService.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);

  private final VmsService service = new VmsService();
  private final VmCreateRequest request = new VmCreateRequest();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "tenantDatacenterGrantRepository", grants);
    ReflectionTestUtils.setField(service, "vmRepository", vms);
    ReflectionTestUtils.setField(service, "tenantQuotaService", quota);
    ReflectionTestUtils.setField(service, "transactionManager", transactions);
    ReflectionTestUtils.setField(service, "vmWorkflowStub", workflow);
    ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
    ReflectionTestUtils.setField(service, "computeProfileService", profiles);

    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(grantId);
    when(grants.findByIdAndTenant_Id(grantId, tenantId)).thenReturn(Optional.of(grant));
    when(vms.save(any()))
        .thenAnswer(
            call -> {
              VmEntity vm = call.getArgument(0);
              vm.setId(vmId);
              return vm;
            });
    request.setName("web-1");
    request.setTenantDatacenterGrantId(grantId);
    request.setSpec(new VmSpec().compute(new ComputeSpec().cpus(2).memorySizeMb(2048)));
  }

  @Test
  void checksLimitsAndSavesInOneTransactionThenDispatches() {
    when(workflow.createVM(any())).thenReturn(JobResponse.newBuilder().setJobId("job-1").build());

    VmCreateResponse response = service.createVm(tenantId, request);

    assertEquals(vmId, response.getId());
    InOrder order = inOrder(transactions, quota, vms, workflow);
    order.verify(transactions).getTransaction(any());
    order.verify(quota).checkVmFits(eq(grantId), any());
    order.verify(vms).save(any());
    order.verify(transactions).commit(any());
    order.verify(workflow).createVM(any());
  }

  @Test
  void rejectedVmIsNeitherSavedNorDispatched() {
    doThrow(new QuotaExceededException(Map.of("maxCpus", "vCPUs: 4 requested, 2 of 5 in use")))
        .when(quota)
        .checkVmFits(any(), any());

    assertThrows(QuotaExceededException.class, () -> service.createVm(tenantId, request));

    verify(vms, never()).save(any());
    verifyNoInteractions(workflow);
  }

  @Test
  void failedDispatchReleasesTheQuota() {
    when(workflow.createVM(any())).thenThrow(new RuntimeException("orchestrator unavailable"));

    assertThrows(RuntimeException.class, () -> service.createVm(tenantId, request));

    verify(vms).markCreateDispatchFailed(vmId);
  }

  @Test
  void profileSizeIsCheckedStoredAndDispatched() {
    UUID profileId = UUID.randomUUID();
    ComputeSpec fromProfile = new ComputeSpec().cpus(4).memorySizeMb(8192);
    when(profiles.applyProfile(profileId, grantId, null)).thenReturn(fromProfile);
    when(workflow.createVM(any())).thenReturn(JobResponse.newBuilder().setJobId("job-1").build());
    request.setSpec(new VmSpec());
    request.setComputeProfileId(profileId);

    service.createVm(tenantId, request);

    verify(quota).checkVmFits(eq(grantId), argThat(spec -> fromProfile.equals(spec.getCompute())));
    verify(vms).save(argThat(vm -> vm.getSpec().contains("\"memorySizeMb\":8192")));
    verify(workflow).createVM(argThat(r -> r.getSpecJson().contains("\"cpus\":4")));
  }

  @Test
  void rejectsVmWithoutASize() {
    request.setSpec(new VmSpec().compute(new ComputeSpec().cpus(2)));

    assertThrows(IllegalArgumentException.class, () -> service.createVm(tenantId, request));

    verifyNoInteractions(quota, workflow);
  }
}
