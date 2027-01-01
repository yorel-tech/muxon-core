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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.Link;
import com.yorel.muxon.api.model.NetworkSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmJob;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.SecurityGroupRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.services.storage.DefaultStorageClassService;
import com.yorel.muxon.services.storage.StorageClassValidationService;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** VM create: the limit check, the insert and the dispatch, in order. */
class VmsServiceCreateQuotaTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();

  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final ComputeProfileService profiles = mock(ComputeProfileService.class);
  private final TenantQuotaService quota = mock(TenantQuotaService.class);
  private final StorageClassValidationService storageClasses =
      mock(StorageClassValidationService.class);
  private final DefaultStorageClassService defaults = mock(DefaultStorageClassService.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow =
      mock(VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub.class);

  private final ContentItemRepository contentItems = mock(ContentItemRepository.class);
  private final ContentLibraryRepository contentLibraries = mock(ContentLibraryRepository.class);
  private final StackRepository stacks = mock(StackRepository.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final SecurityGroupRepository securityGroups = mock(SecurityGroupRepository.class);
  private final SubnetRbacService subnetRbac = mock(SubnetRbacService.class);

  private final JobResponse job =
      JobResponse.newBuilder()
          .setJobId(UUID.randomUUID().toString())
          .setJobType("VM_CREATE")
          .setStatus("PENDING")
          .setEntityType("VM")
          .setCreatedAt("2026-12-24T00:00:00Z")
          .build();

  private final VmsService service = new VmsService();
  private final VmCreateRequest request = new VmCreateRequest();
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "tenantDatacenterGrantRepository", grants);
    ReflectionTestUtils.setField(service, "vmRepository", vms);
    ReflectionTestUtils.setField(service, "tenantQuotaService", quota);
    ReflectionTestUtils.setField(service, "storageClassValidationService", storageClasses);
    ReflectionTestUtils.setField(service, "defaultStorageClasses", defaults);
    ReflectionTestUtils.setField(service, "transactionManager", transactions);
    ReflectionTestUtils.setField(service, "vmWorkflowStub", workflow);
    ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
    ReflectionTestUtils.setField(service, "computeProfileService", profiles);
    ReflectionTestUtils.setField(service, "contentItemRepository", contentItems);
    ReflectionTestUtils.setField(service, "contentLibraryRepository", contentLibraries);
    ReflectionTestUtils.setField(service, "stackRepository", stacks);
    ReflectionTestUtils.setField(service, "subnetRepository", subnets);
    ReflectionTestUtils.setField(service, "securityGroupRepository", securityGroups);
    ReflectionTestUtils.setField(service, "subnetRbacService", subnetRbac);
    ReflectionTestUtils.setField(service, "leaseService", mock(LeaseService.class));

    grant.setId(grantId);
    DatacenterEntity datacenter = new DatacenterEntity();
    datacenter.setId(datacenterId);
    grant.setDatacenter(datacenter);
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
    when(workflow.createVM(any())).thenReturn(job);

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
  void theLimitsAndTheWorkerSeeTheDefaultStorageClass() {
    when(workflow.createVM(any())).thenReturn(job);
    doAnswer(
            call -> {
              call.getArgument(1, VmSpec.class)
                  .setStorage(new StorageSpec().vmStorageClass("standard"));
              return null;
            })
        .when(defaults)
        .fillIn(eq(grant), any());
    when(storageClasses.getEffectiveStorageClasses(tenantId, datacenterId))
        .thenReturn(List.of("standard"));

    service.createVm(tenantId, request);

    ArgumentCaptor<VmEntity> saved = ArgumentCaptor.forClass(VmEntity.class);
    verify(vms).save(saved.capture());
    assertTrue(saved.getValue().getSpec().contains("\"vmStorageClass\":\"standard\""));
    InOrder order = inOrder(defaults, quota);
    order.verify(defaults).fillIn(eq(grant), any());
    order.verify(quota).checkVmFits(eq(grantId), any());
  }

  @Test
  void returnsTheJobWithLinksTheTenantCanUse() {
    when(workflow.createVM(any())).thenReturn(job);

    VmJob created = service.createVm(tenantId, request).getJob();

    assertEquals(job.getJobId(), created.getId().toString());
    assertEquals("VM_CREATE", created.getJobType());
    assertEquals(VmJob.StatusEnum.PENDING, created.getStatus());
    assertEquals(vmId, created.getEntityId());
    assertEquals("web-1", created.getEntityName());
    assertEquals(
        List.of(
            "/api/v1/tenants/" + tenantId + "/jobs/" + job.getJobId(),
            "/api/v1/tenants/" + tenantId + "/vms/" + vmId),
        created.getLinks().stream().map(Link::getHref).toList());
  }

  @Test
  void rejectsStackOfAnotherGrant() {
    request.setStackId(UUID.randomUUID());

    assertUnprocessable();
  }

  @Test
  void rejectsSubnetOfAnotherGrantOnAnyNetworkCard() {
    UUID own = usableSubnet();
    addNics(new NicSpec().subnetId(own), new NicSpec().subnetId(UUID.randomUUID()));

    assertUnprocessable();
  }

  @Test
  void rejectsSecurityGroupOfAnotherVpc() {
    addNics(new NicSpec().subnetId(usableSubnet()).securityGroupIds(List.of(UUID.randomUUID())));

    assertUnprocessable();
  }

  @Test
  void needsAttachPermissionOnEverySubnet() {
    UUID withoutAttach = UUID.randomUUID();
    when(subnets.belongsToGrant(withoutAttach, grantId)).thenReturn(true);
    addNics(new NicSpec().subnetId(usableSubnet()), new NicSpec().subnetId(withoutAttach));

    assertThrows(PermissionDeniedException.class, () -> service.createVm(tenantId, request));
    verify(vms, never()).save(any());
  }

  @Test
  void savesStackAndFirstSubnet() {
    UUID stackId = UUID.randomUUID();
    UUID subnetId = UUID.randomUUID();
    UUID groupId = UUID.randomUUID();
    when(stacks.existsByIdAndTenantDatacenterGrantId(stackId, grantId)).thenReturn(true);
    when(subnets.belongsToGrant(subnetId, grantId)).thenReturn(true);
    when(subnetRbac.canAttach(subnetId, tenantId, stackId)).thenReturn(true);
    when(securityGroups.countInVpcOfSubnet(Set.of(groupId), subnetId)).thenReturn(1L);
    when(workflow.createVM(any())).thenReturn(job);
    request.setStackId(stackId);
    addNics(new NicSpec().subnetId(subnetId).securityGroupIds(List.of(groupId)));

    service.createVm(tenantId, request);

    verify(vms)
        .save(argThat(vm -> stackId.equals(vm.getStackId()) && subnetId.equals(vm.getSubnetId())));
  }

  @Test
  void rejectsDiskInStorageClassTheTenantCannotUse() {
    allowStorageClasses("balanced");
    addDisks(null, disk("balanced"), disk("fast-ssd"));

    assertUnprocessable();
  }

  @Test
  void rejectsDefaultStorageClassTheTenantCannotUse() {
    allowStorageClasses("balanced");
    addDisks("fast-ssd", disk("balanced"));

    assertUnprocessable();
  }

  @Test
  void rejectsStorageClassThatDiffersOnlyInCaseOrSpaces() {
    allowStorageClasses("fast-ssd");
    addDisks(null, disk("Fast-SSD "));

    assertUnprocessable();
  }

  @Test
  void acceptsAllowedStorageClasses() {
    allowStorageClasses("balanced", "fast-ssd");
    when(workflow.createVM(any())).thenReturn(job);
    addDisks("balanced", disk("fast-ssd"), disk(null));

    assertEquals(vmId, service.createVm(tenantId, request).getId());
  }

  @Test
  void needsAClassOnEveryDiskWhenTheGrantLimitsByClass() {
    limitByClass();
    allowStorageClasses("fast-ssd");
    addDisks(null, disk("fast-ssd"), disk(null));

    assertUnprocessable();
  }

  @Test
  void needsADiskWhenTheGrantLimitsByClass() {
    limitByClass();

    assertUnprocessable();
  }

  @Test
  void defaultClassCoversDisksWhenTheGrantLimitsByClass() {
    limitByClass();
    allowStorageClasses("fast-ssd");
    when(workflow.createVM(any())).thenReturn(job);
    addDisks("fast-ssd", disk(null));

    assertEquals(vmId, service.createVm(tenantId, request).getId());
  }

  private void limitByClass() {
    grant.setLimits(Map.of("storageClassLimitsGb", Map.of("fast-ssd", 100)));
  }

  private void allowStorageClasses(String... names) {
    when(storageClasses.getEffectiveStorageClasses(tenantId, datacenterId))
        .thenReturn(List.of(names));
  }

  private void addDisks(String defaultClass, DiskSpec... disks) {
    request
        .getSpec()
        .setStorage(new StorageSpec().vmStorageClass(defaultClass).disks(List.of(disks)));
  }

  private static DiskSpec disk(String storageClass) {
    return new DiskSpec().sizeMb(1024).storageClass(storageClass);
  }

  private UUID usableSubnet() {
    UUID id = UUID.randomUUID();
    when(subnets.belongsToGrant(id, grantId)).thenReturn(true);
    when(subnetRbac.canAttach(id, tenantId, null)).thenReturn(true);
    return id;
  }

  private void addNics(NicSpec... nics) {
    request.getSpec().setNetwork(new NetworkSpec().nics(List.of(nics)));
  }

  private void assertUnprocessable() {
    ResponseStatusException e =
        assertThrows(ResponseStatusException.class, () -> service.createVm(tenantId, request));
    assertEquals(422, e.getStatusCode().value());
    verify(vms, never()).save(any());
    verifyNoInteractions(workflow);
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
  void rejectsANameAlreadyInUse() {
    when(vms.findNamesInUse(grantId, List.of("web-1"))).thenReturn(List.of("web-1"));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.createVm(tenantId, request));

    assertEquals("The datacenter already has a VM named web-1", error.getMessage());
    verify(vms, never()).save(any());
    verifyNoInteractions(workflow);
  }

  @Test
  void severalVmsAreCheckedTogetherAndNotDispatchedYet() {
    VmCreateRequest second = new VmCreateRequest();
    second.setName("web-2");
    second.setTenantDatacenterGrantId(grantId);
    second.setSpec(new VmSpec().compute(new ComputeSpec().cpus(1).memorySizeMb(512)));

    assertEquals(2, service.saveVms(tenantId, grantId, List.of(request, second)).size());

    verify(quota)
        .checkVmsFit(
            eq(grantId),
            argThat(
                specs ->
                    specs.stream()
                        .map(s -> s.getCompute().getCpus())
                        .toList()
                        .equals(List.of(2, 1))));
    verify(vms, times(2)).save(any());
    verifyNoInteractions(workflow);
  }

  @Test
  void savesNoneOfSeveralVmsWhenOneIsRejected() {
    VmCreateRequest second = new VmCreateRequest();
    second.setName("web-2");
    second.setTenantDatacenterGrantId(grantId);
    second.setSpec(new VmSpec());

    assertThrows(
        IllegalArgumentException.class,
        () -> service.saveVms(tenantId, grantId, List.of(request, second)));

    verify(vms, never()).save(any());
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
    when(workflow.createVM(any())).thenReturn(job);
    request.setSpec(new VmSpec());
    request.setComputeProfileId(profileId);

    service.createVm(tenantId, request);

    verify(quota).checkVmFits(eq(grantId), argThat(spec -> fromProfile.equals(spec.getCompute())));
    verify(vms).save(argThat(vm -> vm.getSpec().contains("\"memorySizeMb\":8192")));
    verify(workflow).createVM(argThat(r -> r.getSpecJson().contains("\"cpus\":4")));
  }

  @Test
  void disksBeyondTheTemplatesAreCheckedStoredAndDispatched() {
    ContentItemEntity template = template();
    when(contentItems.findById(template.getId())).thenReturn(Optional.of(template));
    when(workflow.createVM(any())).thenReturn(job);
    allowStorageClasses("hdd");
    request.setContentItemId(template.getId());
    request
        .getSpec()
        .setStorage(
            new StorageSpec()
                .disks(
                    List.of(
                        new DiskSpec().sizeMb(20480),
                        new DiskSpec().sizeMb(102400).storageClass("hdd"))));

    service.createVm(tenantId, request);

    verify(quota)
        .checkVmFits(
            eq(grantId),
            argThat(
                spec ->
                    spec.getStorage().getDisks().stream()
                        .map(DiskSpec::getSizeMb)
                        .toList()
                        .equals(List.of(20480, 102400))));
    verify(vms).save(argThat(vm -> vm.getSpec().contains("\"sizeMb\":102400")));
    verify(workflow).createVM(argThat(r -> r.getSpecJson().contains("\"sizeMb\":102400")));
  }

  @Test
  void rejectsMoreDisksThanAVmCanHave() {
    request
        .getSpec()
        .setStorage(new StorageSpec().disks(Collections.nCopies(32, new DiskSpec().sizeMb(1024))));

    assertThrows(IllegalArgumentException.class, () -> service.createVm(tenantId, request));

    verifyNoInteractions(quota, workflow);
  }

  private ContentItemEntity template() {
    ContentLibraryEntity library = new ContentLibraryEntity();
    library.setId(UUID.randomUUID());
    library.setTenantId(tenantId);
    when(contentLibraries.findById(library.getId())).thenReturn(Optional.of(library));
    ContentItemEntity template = new ContentItemEntity();
    template.setLibraryId(library.getId());
    template.setId(UUID.randomUUID());
    template.setContentType("vm_template");
    template.setContentStatus("available");
    template.setTemplateSpec(
        Map.of(
            "spec",
            Map.of(
                "compute", Map.of("cpuCores", 1, "memoryMB", 1024),
                "disks", List.of(Map.of("id", "root", "sizeBytes", 1073741824L)))));
    return template;
  }

  @Test
  void rejectsVmWithoutASize() {
    request.setSpec(new VmSpec().compute(new ComputeSpec().cpus(2)));

    assertThrows(IllegalArgumentException.class, () -> service.createVm(tenantId, request));

    verifyNoInteractions(quota, workflow);
  }

  @Test
  void previewsTheSizeAProfileGivesWithoutSaving() {
    UUID profileId = UUID.randomUUID();
    ComputeSpec small = new ComputeSpec().cpus(1).memorySizeMb(2048);
    when(profiles.applyProfile(eq(profileId), eq(grantId), any())).thenReturn(small);
    request.setComputeProfileId(profileId);

    assertEquals(small, service.preview(tenantId, List.of(request)).get(0).after().getCompute());

    verify(vms, never()).save(any());
    verifyNoInteractions(quota, workflow);
  }

  @Test
  void asksForApprovalAfterTheChecksAndBeforeTheVmIsSaved() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    when(workflow.createVM(any())).thenReturn(job);
    request.setApprovalNote("for the launch");

    service.createVm(tenantId, request);

    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.VM_CREATE, change.kind());
    assertEquals(tenantId, change.tenantId());
    assertEquals(grantId, change.grantId());
    assertEquals("web-1", change.targetName());
    assertEquals("for the launch", change.note());
    assertNull(change.vms().get(0).before());
    assertEquals(2, change.vms().get(0).after().getCompute().getCpus());
  }

  @Test
  void aHeldRequestCreatesNoVmAndStartsNoJob() {
    service.setApprovals(ApprovalsForTests.holding());

    assertThrows(ApprovalsForTests.Held.class, () -> service.createVm(tenantId, request));

    verify(quota).checkVmFits(any(), any());
    verify(vms, never()).save(any());
    verify(transactions, never()).commit(any());
    verify(workflow, never()).createVM(any());
  }

  @Test
  void aRequestThatDoesNotFitTheQuotaIsNotSentForApproval() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    org.mockito.Mockito.doThrow(new IllegalStateException("over the limit"))
        .when(quota)
        .checkVmFits(any(), any());

    assertThrows(IllegalStateException.class, () -> service.createVm(tenantId, request));

    assertTrue(gate.changes().isEmpty());
  }

  @Test
  void theGateGetsTheRequestAsItWasSent() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    when(workflow.createVM(any())).thenReturn(job);
    var sent = new ObjectMapper().valueToTree(request);

    service.createVm(tenantId, request);

    assertEquals(sent, gate.only().request());
  }

  @Test
  void theVmIsCheckedForPlacementBeforeItIsBuilt() {
    VmPlacement placement = mock(VmPlacement.class);
    service.setPlacement(placement);
    UUID group = UUID.randomUUID();
    request.setPlacementGroupId(group);
    doThrow(new ResponseStatusException(HttpStatusCode.valueOf(422), "no server"))
        .when(placement)
        .check(grantId, List.of(vmId), true);

    assertThrows(ResponseStatusException.class, () -> service.createVm(tenantId, request));

    InOrder order = inOrder(placement, vms, transactions);
    order
        .verify(placement)
        .prepare(eq(tenantId), eq(grantId), eq(datacenterId), eq(group), any(), any());
    order.verify(vms).save(any());
    order.verify(vms).flush();
    order.verify(placement).created(eq(datacenterId), eq(vmId), any());
    order.verify(transactions).rollback(any());
    verify(workflow, never()).createVM(any());
  }

  @Test
  void theSizeOfATemplateDoesNotHideTheHardwareThatWasAskedFor() {
    when(workflow.createVM(any())).thenReturn(job);
    VmPlacement placement = mock(VmPlacement.class);
    service.setPlacement(placement);
    UUID profile = UUID.randomUUID();
    List<DeviceRequest> devices = List.of(new DeviceRequest().type("gpu").count(1));
    when(profiles.applyProfile(eq(profile), eq(grantId), any()))
        .thenReturn(new ComputeSpec().cpus(2).memorySizeMb(2048).cpuType("v3"));
    when(profiles.devicesOf(profile, grantId)).thenReturn(devices);
    request.setComputeProfileId(profile);

    service.createVm(tenantId, request);

    ArgumentCaptor<VmSpec> spec = ArgumentCaptor.forClass(VmSpec.class);
    verify(placement).prepare(any(), any(), any(), any(), spec.capture(), any());
    assertEquals("v3", spec.getValue().getCompute().getCpuType());
    assertEquals(devices, spec.getValue().getDevices());
  }
}
