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
package com.yorel.muxon.services.blueprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.BlueprintDeployRequest;
import com.yorel.muxon.api.model.BlueprintDeployment;
import com.yorel.muxon.api.model.BlueprintVm;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.api.model.ComputeProfile;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCreateResponse;
import com.yorel.muxon.api.model.VmJob;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.BlueprintEntity;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.SecurityGroupEntity;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.repository.BlueprintRepository;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.SecurityGroupRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.ComputeProfileService;
import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.VmsService.NewVm;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import jakarta.validation.Validation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class BlueprintDeployServiceTest {

  private static final String YAML =
      """
      formatVersion: 1
      inputs:
        network: {type: subnet}
        password: {type: string, secret: true}
      resources:
        web:
          type: vm
          count: 2
          template: ubuntu
          profile: Small
          networks: [{subnet: "${input.network}", securityGroups: [web]}]
          customization: {linux: {users: [{name: admin, password: "${input.password}"}]}}
        db:
          type: vm
          cpus: 4
          memoryMb: 8192
          storageClass: fast-ssd
          disks: [{sizeGb: 40}, {sizeGb: 200, storageClass: balanced}]
      """;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID stackId = UUID.randomUUID();
  private final UUID profileId = UUID.randomUUID();
  private final UUID publishedId = UUID.randomUUID();

  private final BlueprintRepository blueprints = mock(BlueprintRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final SecurityGroupRepository groups = mock(SecurityGroupRepository.class);
  private final ContentItemRepository items = mock(ContentItemRepository.class);
  private final ComputeProfileService profiles = mock(ComputeProfileService.class);
  private final StackService stacks = mock(StackService.class);
  private final VmsService vms = mock(VmsService.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

  private final BlueprintDeployService service =
      new BlueprintDeployService(
          new BlueprintService(blueprints),
          new BlueprintReferences(subnets, groups, items, profiles),
          grants,
          stacks,
          vms,
          authorization,
          Validation.buildDefaultValidatorFactory().getValidator(),
          new ObjectMapper(),
          transactions);

  private final BlueprintEntity blueprint = new BlueprintEntity();
  private final StackEntity stack = new StackEntity();
  private final SubnetEntity subnet = subnet("prod", "app");
  private final ContentItemEntity template = new ContentItemEntity();
  private final SecurityGroupEntity group = new SecurityGroupEntity();
  private final BlueprintDeployRequest request =
      new BlueprintDeployRequest()
          .tenantDatacenterGrantId(grantId)
          .stackName("shop")
          .inputs(Map.of("network", "app", "password", "s3cret"));

  @BeforeEach
  void setUp() {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal("u", "u", List.of()), null));
    when(authorization.isAllowedForTenant(any(), any(), eq(tenantId.toString()))).thenReturn(true);

    blueprint.setId(UUID.randomUUID());
    blueprint.setTenantId(tenantId);
    blueprint.setDefinition(YAML);
    when(blueprints.findByIdAndTenantId(blueprint.getId(), tenantId))
        .thenReturn(Optional.of(blueprint));

    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(grantId);
    DatacenterEntity datacenter = new DatacenterEntity();
    datacenter.setId(datacenterId);
    grant.setDatacenter(datacenter);
    when(grants.findByIdAndTenant_Id(grantId, tenantId)).thenReturn(Optional.of(grant));
    stack.setId(stackId);
    when(stacks.create(tenantId, datacenterId, "shop", null, null, null)).thenReturn(stack);

    when(subnets.findInGrantByStatusNot(eq(grantId), any())).thenReturn(List.of(subnet));
    template.setId(UUID.randomUUID());
    when(items.findTemplatesByName(any(), eq("ubuntu"))).thenReturn(List.of(template));
    group.setId(UUID.randomUUID());
    group.setName("web");
    when(groups.findByVpcId(subnet.getVpc().getId())).thenReturn(List.of(group));
    when(profiles.listUsableProfiles(tenantId, grantId))
        .thenReturn(List.of(new ComputeProfile().id(profileId).name("Small")));

    when(vms.saveVms(eq(tenantId), eq(grantId), any()))
        .thenAnswer(
            call ->
                call.<List<VmCreateRequest>>getArgument(2).stream()
                    .map(BlueprintDeployServiceTest::saved)
                    .toList());
    when(vms.dispatchCreate(eq(tenantId), any()))
        .thenAnswer(call -> new VmCreateResponse().job(new VmJob().id(UUID.randomUUID())));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private static NewVm saved(VmCreateRequest request) {
    VmEntity vm = new VmEntity();
    vm.setId(UUID.randomUUID());
    vm.setName(request.getName());
    return new NewVm(vm, request.getSpec(), request, null, null);
  }

  private static SubnetEntity subnet(String vpcName, String name) {
    VpcEntity vpc = new VpcEntity();
    vpc.setId(UUID.randomUUID());
    vpc.setName(vpcName);
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setName(name);
    subnet.setVpc(vpc);
    return subnet;
  }

  private BlueprintDeployment deploy() {
    return service.deploy(tenantId, blueprint.getId(), request);
  }

  @Test
  void turnsTheBlueprintIntoVmRequests() {
    deploy();

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<VmCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
    verify(vms).saveVms(eq(tenantId), eq(grantId), captor.capture());
    List<VmCreateRequest> requests = captor.getValue();
    assertEquals(
        List.of("shop-web-1", "shop-web-2", "shop-db"),
        requests.stream().map(VmCreateRequest::getName).toList());

    VmCreateRequest web = requests.get(0);
    assertEquals(stackId, web.getStackId());
    assertEquals(template.getId(), web.getContentItemId());
    assertEquals(profileId, web.getComputeProfileId());
    var nic = web.getSpec().getNetwork().getNics().get(0);
    assertEquals(subnet.getId(), nic.getSubnetId());
    assertEquals(List.of(group.getId()), nic.getSecurityGroupIds());
    assertTrue(nic.getIsPrimary());
    assertEquals("s3cret", web.getCustomization().getLinux().getUsers().get(0).getPassword());

    var db = requests.get(2).getSpec();
    assertEquals(4, db.getCompute().getCpus());
    assertEquals(8192, db.getCompute().getMemorySizeMb());
    assertEquals("fast-ssd", db.getStorage().getVmStorageClass());
    assertEquals(40 * 1024, db.getStorage().getDisks().get(0).getSizeMb());
    assertEquals("balanced", db.getStorage().getDisks().get(1).getStorageClass());
    assertEquals(blueprint.getId(), stack.getBlueprintId());
  }

  @Test
  void startsTheVmsOnlyAfterTheStackIsCommitted() {
    BlueprintDeployment deployment = deploy();

    InOrder order = inOrder(transactions, stacks, vms);
    order.verify(transactions).getTransaction(any());
    order.verify(stacks).create(any(), any(), any(), any(), any(), any());
    order.verify(vms).saveVms(any(), any(), any());
    order.verify(transactions).commit(any());
    order.verify(vms, org.mockito.Mockito.times(3)).dispatchCreate(any(), any());
    assertEquals(stackId, deployment.getStackId());
    assertEquals(datacenterId, deployment.getDatacenterId());
    assertEquals(
        List.of("web", "web", "db"),
        deployment.getVms().stream().map(BlueprintVm::getResource).toList());
    assertNotNull(deployment.getVms().get(0).getJobId());
  }

  @Test
  void reportsAVmThatCouldNotBeStartedAndGoesOn() {
    when(vms.dispatchCreate(eq(tenantId), any()))
        .thenThrow(new IllegalStateException("orchestrator unavailable"))
        .thenReturn(new VmCreateResponse().job(new VmJob().id(UUID.randomUUID())));

    List<BlueprintVm> result = deploy().getVms();

    assertEquals(
        List.of(
            BlueprintVm.StatusEnum.ERROR,
            BlueprintVm.StatusEnum.PENDING,
            BlueprintVm.StatusEnum.PENDING),
        result.stream().map(BlueprintVm::getStatus).toList());
    assertNotNull(result.get(0).getError());
  }

  @Test
  void aRejectedVmRollsTheStackBack() {
    when(vms.saveVms(any(), any(), any())).thenThrow(new IllegalArgumentException("no"));

    assertThrows(IllegalArgumentException.class, this::deploy);

    verify(transactions).rollback(any());
  }

  @Test
  void findsASubnetByVpcAndName() {
    SubnetEntity other = subnet("test", "app");
    when(subnets.findInGrantByStatusNot(eq(grantId), any())).thenReturn(List.of(other, subnet));

    ResponseStatusException ambiguous = assertThrows(ResponseStatusException.class, this::deploy);
    assertEquals(422, ambiguous.getStatusCode().value());
    assertTrue(ambiguous.getReason().contains("more than one subnet named app"));

    request.setInputs(Map.of("network", "prod/app", "password", "s3cret"));
    assertEquals(3, deploy().getVms().size());
  }

  @Test
  void rejectsNamesThatDoNotExist() {
    request.setInputs(Map.of("network", "nowhere", "password", "s3cret"));
    assertEquals(
        "This datacenter has no subnet named nowhere",
        assertThrows(ResponseStatusException.class, this::deploy).getReason());
  }

  @Test
  void appliesTheLimitsOfTheVmApi() {
    blueprint.setDefinition(
        "{formatVersion: 1, resources: {a: {type: vm, cpus: 500, memoryMb: 1024,"
            + " disks: [{sizeGb: 1}]}}}");
    request.setInputs(null);

    String error = assertThrows(IllegalArgumentException.class, this::deploy).getMessage();

    assertTrue(error.startsWith("resources.a: spec.compute.cpus"), error);
  }

  @Test
  void needsATemplateOrADisk() {
    blueprint.setDefinition("{formatVersion: 1, resources: {a: {type: vm, cpus: 1}}}");
    request.setInputs(null);

    String error = assertThrows(IllegalArgumentException.class, this::deploy).getMessage();

    assertEquals("resources.a needs a template or at least one disk", error);
  }

  @Test
  void needsPermissionToCreateVmsAndReadBlueprints() {
    for (String action : List.of("vm:manage", "blueprint:read")) {
      when(authorization.isAllowedForTenant(any(), eq(action), any())).thenReturn(false);
      assertThrows(PermissionDeniedException.class, this::deploy);
      when(authorization.isAllowedForTenant(any(), eq(action), any())).thenReturn(true);
    }
    verifyNoInteractions(stacks, vms);
  }

  @Test
  void doesNotFindABlueprintOfAnotherTenant() {
    UUID other = UUID.randomUUID();
    when(authorization.isAllowedForTenant(any(), any(), eq(other.toString()))).thenReturn(true);

    assertThrows(
        EntityNotFoundException.class, () -> service.deploy(other, blueprint.getId(), request));
  }

  @Test
  void previewsTheVmsWithoutCreatingAnything() {
    List<GovernedChange.VmChange> changes =
        List.of(new GovernedChange.VmChange("web", null, new VmSpec(), template.getId()));
    when(vms.preview(eq(tenantId), any())).thenReturn(changes);

    // The password is not needed.
    assertEquals(
        changes,
        service.previewChanges(tenantId, blueprint.getId(), grantId, Map.of("network", "app")));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<VmCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
    verify(vms).preview(eq(tenantId), captor.capture());
    VmCreateRequest web = captor.getValue().get(0);
    assertEquals(profileId, web.getComputeProfileId());
    assertEquals(null, web.getCustomization());
    assertEquals(null, web.getStackId());
    verify(vms, never()).saveVms(any(), any(), any());
    verify(stacks, never()).create(any(), any(), any(), any(), any(), any());
    assertEquals(
        List.of(changes.get(0).after()),
        service.preview(tenantId, blueprint.getId(), grantId, Map.of("network", "app")));
  }

  @Test
  void previewNamesTheVmsAfterTheStackOnceItHasAName() {
    Map<String, Object> inputs = Map.of("network", "app");
    BlueprintSource source = published(Map.of(), (stack, saved) -> {});
    service.previewChanges(tenantId, blueprint.getId(), grantId, "shop", inputs);
    service.previewChanges(tenantId, source, grantId, "shop", inputs);
    service.previewChanges(tenantId, source, grantId, null, inputs);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<VmCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
    verify(vms, times(3)).preview(eq(tenantId), captor.capture());
    assertEquals(
        List.of("shop-web-1", "shop-web-1", "preview-web-1"),
        captor.getAllValues().stream().map(requests -> requests.get(0).getName()).toList());
  }

  @Test
  void previewIgnoresTheRulesOfPasswords() {
    String yaml =
        YAML.replace("secret: true}", "secret: true, minLength: 12, pattern: '[a-z]+-[0-9]+'}");
    BlueprintSource source = new BlueprintSource(publishedId, yaml, Map.of(), null, (s, v) -> {});

    service.previewChanges(tenantId, source, grantId, Map.of("network", "app"));
    service.previewChanges(
        tenantId, source, grantId, Map.of("network", "app", "password", "too short"));
    verify(vms, times(2)).preview(eq(tenantId), any());

    // A deployment still checks the password.
    BlueprintDeployRequest request =
        new BlueprintDeployRequest()
            .stackName("shop")
            .tenantDatacenterGrantId(grantId)
            .inputs(Map.of("network", "app", "password", "too short"));
    assertThrows(IllegalArgumentException.class, () -> service.deploy(tenantId, source, request));
    verify(vms, never()).saveVms(any(), any(), any());
  }

  @Test
  void previewChecksInputsAndPermissions() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.preview(tenantId, blueprint.getId(), grantId, Map.of()));
    when(authorization.isAllowedForTenant(any(), eq("vm:manage"), any())).thenReturn(false);
    assertThrows(
        PermissionDeniedException.class,
        () -> service.preview(tenantId, blueprint.getId(), grantId, Map.of("network", "app")));
  }

  private BlueprintSource published(Map<String, UUID> templates, BlueprintSource.OnSaved onSaved) {
    return new BlueprintSource(publishedId, YAML, templates, "the original request", onSaved);
  }

  @Test
  void deploysAPublishedDefinitionWithTheTemplatesItWasPublishedWith() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    UUID pinned = UUID.randomUUID();
    when(items.existsById(pinned)).thenReturn(true);
    List<UUID> saved = new ArrayList<>();

    BlueprintDeployment deployment =
        service.deploy(
            tenantId,
            published(
                Map.of("ubuntu", pinned),
                (stackId, vmIds) -> {
                  saved.add(stackId);
                  saved.addAll(vmIds);
                }),
            request);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<VmCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
    verify(vms).saveVms(eq(tenantId), eq(grantId), captor.capture());
    assertEquals(pinned, captor.getValue().get(0).getContentItemId());
    verify(items, never()).findTemplatesByName(any(), any());
    // The stack does not point to a blueprint of the tenant.
    assertNull(stack.getBlueprintId());
    List<UUID> expected = new ArrayList<>(List.of(stackId));
    deployment.getVms().forEach(vm -> expected.add(vm.getId()));
    assertEquals(expected, saved);
    GovernedChange change = gate.only();
    assertEquals(publishedId, change.targetId());
    assertEquals("the original request", change.request());
  }

  @Test
  void namesAPublishedTemplateThatWasDeleted() {
    BlueprintSource source = published(Map.of("ubuntu", UUID.randomUUID()), (stackId, vmIds) -> {});

    ResponseStatusException refused =
        assertThrows(
            ResponseStatusException.class, () -> service.deploy(tenantId, source, request));

    assertEquals(422, refused.getStatusCode().value());
    assertTrue(refused.getReason().contains("ubuntu"), refused.getReason());
  }

  @Test
  void aFailureWhileSavingAPublishedDeploymentUndoesItAndStartsNoVm() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    BlueprintSource source =
        published(
            Map.of(),
            (stackId, vmIds) -> {
              throw new IllegalStateException("retired meanwhile");
            });

    assertThrows(IllegalStateException.class, () -> service.deploy(tenantId, source, request));

    verify(transactions).rollback(any());
    verify(vms, never()).dispatchCreate(any(), any());
    assertEquals(List.of(), gate.changes());
  }

  @Test
  void aPublishedBlueprintNeedsTheSamePermissions() {
    when(authorization.isAllowedForTenant(any(), eq("vm:manage"), any())).thenReturn(false);
    BlueprintSource source = published(Map.of(), (stackId, vmIds) -> {});

    assertThrows(PermissionDeniedException.class, () -> service.deploy(tenantId, source, request));
    assertThrows(
        PermissionDeniedException.class,
        () -> service.previewChanges(tenantId, source, grantId, Map.of("network", "app")));
    verifyNoInteractions(stacks, vms);
  }

  @Test
  void asksOnceForAllVmsOfADeployment() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());

    deploy();

    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.BLUEPRINT_DEPLOY, change.kind());
    assertEquals(blueprint.getId(), change.targetId());
    assertEquals("shop", change.targetName());
    assertEquals(
        List.of("shop-web-1", "shop-web-2", "shop-db"),
        change.vms().stream().map(GovernedChange.VmChange::name).toList());
    assertEquals(template.getId(), change.vms().get(0).templateId());
  }

  @Test
  void aHeldDeploymentIsRolledBackAndStartsNoVm() {
    service.setApprovals(ApprovalsForTests.holding());

    assertThrows(ApprovalsForTests.Held.class, this::deploy);

    verify(transactions).rollback(any());
    verify(transactions, never()).commit(any());
    verify(vms, never()).dispatchCreate(any(), any());
  }

  @Test
  void theStackGetsItsPlacementGroups() {
    UUID placementGroup = UUID.randomUUID();
    VmPlacement placement = mock(VmPlacement.class);
    when(placement.createGroup(
            tenantId, grantId, stackId, "shop-near", GroupRule.Kind.TOGETHER, false))
        .thenReturn(placementGroup);
    service.setPlacement(placement);
    blueprint.setDefinition(
        """
        formatVersion: 1
        placementGroups: {near: {rule: together}}
        resources:
          a: {type: vm, template: ubuntu, placementGroup: near, cpuType: v3,
              devices: [{type: gpu}, {type: nic, count: 2}]}
          b: {type: vm, template: ubuntu, moveWhileRunning: false}
        """);
    request.setInputs(Map.of());

    deploy();

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<VmCreateRequest>> captor = ArgumentCaptor.forClass(List.class);
    verify(vms).saveVms(eq(tenantId), eq(grantId), captor.capture());
    VmCreateRequest first = captor.getValue().get(0);
    assertEquals(placementGroup, first.getPlacementGroupId());
    assertEquals("v3", first.getSpec().getCompute().getCpuType());
    assertEquals(
        List.of(new DeviceRequest().type("gpu").count(1), new DeviceRequest().type("nic").count(2)),
        first.getSpec().getDevices());
    assertEquals(null, captor.getValue().get(1).getPlacementGroupId());
    assertEquals(null, first.getMoveWhileRunning());
    assertEquals(false, captor.getValue().get(1).getMoveWhileRunning());
  }

  @Test
  void aBlueprintWithHardwareIsNotSavedWithoutTheEnterpriseEdition() {
    BlueprintService saving = new BlueprintService(blueprints);
    BlueprintWrite write =
        new BlueprintWrite()
            .name("gpu")
            .definition("{formatVersion: 1, resources: {a: {type: vm, template: t, cpuType: v3}}}");

    ResponseStatusException refused =
        assertThrows(ResponseStatusException.class, () -> saving.create(tenantId, write));
    assertEquals(422, refused.getStatusCode().value());
  }

  @Test
  void aBlueprintWithPlacementGroupsNeedsNoEnterpriseEdition() {
    BlueprintService saving = new BlueprintService(blueprints);
    when(blueprints.saveAndFlush(any()))
        .thenAnswer(
            call -> {
              BlueprintEntity saved = call.getArgument(0);
              ReflectionTestUtils.setField(saved, "createdAt", Instant.now());
              ReflectionTestUtils.setField(saved, "updatedAt", Instant.now());
              return saved;
            });

    saving.create(
        tenantId,
        new BlueprintWrite()
            .name("db")
            .definition(
                "{formatVersion: 1, placementGroups: {db: {rule: apart}},"
                    + " resources: {a: {type: vm, template: t, placementGroup: db}}}"));

    verify(blueprints).saveAndFlush(any());
  }

  @Test
  void nothingIsDeployedWhenTheDatacenterIsTooSmallForItsGroups() {
    VmPlacement placement = mock(VmPlacement.class);
    when(placement.createGroup(any(), any(), any(), any(), any(), anyBoolean()))
        .thenThrow(new TooFewNodesForGroupsException());
    service.setPlacement(placement);
    blueprint.setDefinition(
        """
        formatVersion: 1
        placementGroups: {db: {rule: apart}}
        resources:
          a: {type: vm, template: ubuntu, placementGroup: db}
        """);
    request.setInputs(Map.of());

    assertThrows(TooFewNodesForGroupsException.class, this::deploy);

    verify(vms, never()).dispatchCreate(any(), any());
  }
}
