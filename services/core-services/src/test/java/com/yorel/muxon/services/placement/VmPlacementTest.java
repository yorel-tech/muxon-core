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
package com.yorel.muxon.services.placement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.VmPlacementGroup;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.CapacityRules;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.GroupView;
import com.yorel.muxon.db.placement.PlacementStore.NamedType;
import com.yorel.muxon.db.placement.PolicyRule;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.placement.VmTraits;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

class VmPlacementTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID groupId = UUID.randomUUID();
  private final UUID gpuId = UUID.randomUUID();
  private final NamedType v3 = new NamedType(UUID.randomUUID(), "x86-64-v3");
  private final PlacementStore store = mock(PlacementStore.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final UserPrincipal user = new UserPrincipal("u-1", "dana", List.of());
  private final PlacementPolicy edition = mock(PlacementPolicy.class);
  private final VmPlacement placement = VmPlacementsForTests.with(edition, store, authorization);
  private final VmPlacement core = VmPlacementsForTests.with(null, store, authorization);
  private final VmEntity vm = new VmEntity();
  private final VmSpec spec = new VmSpec().compute(new ComputeSpec().cpus(2));

  @BeforeEach
  void setUp() {
    when(store.isGroupOf(groupId, grantId)).thenReturn(true);
    when(store.cpuType(datacenterId, "x86-64-v3")).thenReturn(Optional.of(v3));
    when(store.defaultCpuType(datacenterId)).thenReturn(Optional.empty());
    when(store.deviceTypes(datacenterId)).thenReturn(Map.of("gpu", gpuId));
    when(authorization.isAllowedForTenant(user, "placement_group:read", tenantId.toString()))
        .thenReturn(true);
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(user, null));
    nodes(3);
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private void nodes(int count) {
    when(store.nodesOf(grantId))
        .thenReturn(Stream.generate(UUID::randomUUID).limit(count).toList());
  }

  private void prepare(VmPlacement by, UUID group) {
    by.prepare(tenantId, grantId, datacenterId, group, spec, vm);
  }

  private static void assertUnprocessable(String text, Runnable call) {
    ResponseStatusException refused = assertThrows(ResponseStatusException.class, call::run);
    assertEquals(422, refused.getStatusCode().value());
    assertTrue(refused.getReason().contains(text), refused.getReason());
  }

  @Test
  void aPlainVmNeedsNoEdition() {
    prepare(core, null);

    assertNull(vm.getCpuTypeId());
    assertNull(vm.getPlacementGroupId());
    assertNull(spec.getDevices());
  }

  @Test
  void hardwareNeedsTheEnterpriseEditionButGroupsDoNot() {
    prepare(core, groupId);
    assertEquals(groupId, vm.getPlacementGroupId());

    spec.getCompute().setCpuType("x86-64-v3");
    assertUnprocessable("Enterprise", () -> prepare(core, null));
    spec.getCompute().setCpuType(null);
    spec.setDevices(List.of(new DeviceRequest().type("gpu")));
    assertUnprocessable("Enterprise", () -> prepare(core, null));
  }

  @Test
  void theVmKeepsWhatItAsksFor() {
    spec.getCompute().setCpuType("x86-64-v3");
    spec.setDevices(
        List.of(new DeviceRequest().type("gpu"), new DeviceRequest().type("gpu").count(2)));

    prepare(placement, groupId);

    assertEquals(groupId, vm.getPlacementGroupId());
    assertEquals(v3.id(), vm.getCpuTypeId());
    assertEquals(List.of(new DeviceRequest().type("gpu").count(3)), spec.getDevices());
    placement.created(datacenterId, vm.getId(), spec);
    verify(store).addDevices(vm.getId(), List.of(gpuId, gpuId, gpuId));
  }

  @Test
  void aGroupOfAnotherGrantIsNotFound() {
    assertThrows(EntityNotFoundException.class, () -> prepare(placement, UUID.randomUUID()));
  }

  @Test
  void aGroupNeedsThePermissionToReadGroups() {
    when(authorization.isAllowedForTenant(any(), any(), any())).thenReturn(false);
    assertThrows(PermissionDeniedException.class, () -> prepare(core, groupId));
    SecurityContextHolder.clearContext();
    assertThrows(PermissionDeniedException.class, () -> prepare(core, groupId));
    assertNull(vm.getPlacementGroupId());
  }

  @Test
  void theDefaultCpuTypeIsUsedUnlessTheVmIsNested() {
    when(store.defaultCpuType(datacenterId)).thenReturn(Optional.of(v3));
    prepare(core, null);
    assertEquals("x86-64-v3", spec.getCompute().getCpuType());
    assertEquals(v3.id(), vm.getCpuTypeId());

    VmEntity nested = new VmEntity();
    VmSpec nestedSpec = new VmSpec().compute(new ComputeSpec().nestedVirtualization(true));
    core.prepare(tenantId, grantId, datacenterId, null, nestedSpec, nested);
    assertNull(nested.getCpuTypeId());

    nestedSpec.getCompute().setCpuType("x86-64-v3");
    assertThrows(
        IllegalArgumentException.class,
        () -> placement.prepare(tenantId, grantId, datacenterId, null, nestedSpec, nested));
  }

  @Test
  void whatTheDatacenterDoesNotOfferIsRefused() {
    spec.getCompute().setCpuType("v9");
    assertUnprocessable("v9", () -> prepare(placement, null));
    spec.getCompute().setCpuType(null);
    spec.setDevices(List.of(new DeviceRequest().type("fpga")));
    assertUnprocessable("fpga", () -> prepare(placement, null));
    spec.setDevices(List.of(new DeviceRequest().type("gpu").count(17)));
    assertThrows(IllegalArgumentException.class, () -> prepare(placement, null));
  }

  // The check of the API

  private void cluster(List<NodeState> nodes, List<PolicyRule> policies, String os) {
    when(store.nodesOf(grantId)).thenReturn(nodes.stream().map(NodeState::id).toList());
    when(store.load(any(), any(), any()))
        .thenReturn(new ClusterState(nodes, List.of(), policies, Set.of(), false));
    when(store.requests(any()))
        .thenReturn(
            List.of(
                new PlacementRequest(
                    vm.getId(),
                    "web",
                    1024,
                    1,
                    new VmTraits(os, tenantId, null, Set.of()),
                    null,
                    null,
                    List.of(),
                    Set.of("local-lvm"))));
  }

  private static NodeState node(List<String> storages) {
    return new NodeState(
        UUID.randomUUID(), "pve1", true, 65536, 8, null, null, storages, null, 0, 0, 0);
  }

  private void check() {
    placement.check(grantId, List.of(UUID.randomUUID()), true);
  }

  @Test
  void aVmThatNoNodeCanTakeIsRefused() {
    cluster(List.of(node(List.of("local-lvm"))), List.of(), null);
    check();

    cluster(List.of(node(List.of("nfs"))), List.of(), null);
    assertThrows(NoNodeFitsException.class, this::check);
  }

  @Test
  void withoutKnownNodesThereIsNothingToCheck() {
    nodes(0);
    check();
    verify(store, never()).load(any(), any(), any());
  }

  @Test
  void aPolicyByOperatingSystemNeedsToKnowIt() {
    NodeState node = node(null);
    PolicyRule windows =
        new PolicyRule(
            UUID.randomUUID(),
            "windows-hosts",
            UUID.randomUUID(),
            Set.of(node.id()),
            PolicyRule.Effect.RUN_ON,
            Strength.REQUIRED,
            false,
            Set.of("windows"),
            Set.of(),
            Set.of(),
            Set.of());
    cluster(List.of(node), List.of(windows), null);
    assertUnprocessable("spec.os.type", this::check);
    placement.check(grantId, List.of(UUID.randomUUID()), false);

    cluster(List.of(node), List.of(windows), "linux");
    check();
  }

  // Groups

  @Test
  void aStackGetsItsOwnGroup() {
    UUID stackId = UUID.randomUUID();
    placement.createGroup(tenantId, grantId, stackId, "shop-db", GroupRule.Kind.APART, true);
    verify(store).createGroup(grantId, stackId, "shop-db", GroupRule.Kind.APART, Strength.REQUIRED);

    when(store.hasGroupNamed(grantId, "shop-db")).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () ->
            placement.createGroup(
                tenantId, grantId, stackId, "shop-db", GroupRule.Kind.APART, true));
  }

  @Test
  void groupsNeedThreeServers() {
    for (int count = 0; count < 3; count++) {
      nodes(count);
      assertThrows(
          TooFewNodesForGroupsException.class,
          () ->
              core.createGroup(
                  tenantId, grantId, UUID.randomUUID(), "db", GroupRule.Kind.APART, true));
    }
    verify(store, never()).createGroup(any(), any(), any(), any(), any());

    nodes(3);
    core.createGroup(tenantId, grantId, null, "db", GroupRule.Kind.APART, true);
    verify(store).createGroup(grantId, null, "db", GroupRule.Kind.APART, Strength.REQUIRED);
  }

  @Test
  void aVmStillJoinsAGroupOfADatacenterThatBecameTooSmall() {
    nodes(2);
    prepare(core, groupId);
    assertEquals(groupId, vm.getPlacementGroupId());
  }

  @Test
  void aVmShowsItsGroup() {
    UUID other = UUID.randomUUID();
    UUID first = UUID.randomUUID();
    UUID node = UUID.randomUUID();
    when(store.groupIdsOf(List.of(first, other))).thenReturn(Map.of(first, groupId));
    when(store.groups(any()))
        .thenReturn(
            List.of(
                new GroupView(
                    new GroupRule(groupId, "db", GroupRule.Kind.APART, Strength.PREFERRED),
                    null,
                    Map.of(first, node, UUID.randomUUID(), node))));

    assertEquals(
        Map.of(
            first,
            new VmPlacementGroup()
                .id(groupId)
                .name("db")
                .rule(VmPlacementGroup.RuleEnum.APART)
                .strength(VmPlacementGroup.StrengthEnum.PREFERRED)
                .state(VmPlacementGroup.StateEnum.NOT_MET)),
        placement.groupsOf(List.of(first, other)));
  }

  // Guarantees and sizes

  @Test
  void aGuaranteeNeedsTheEnterpriseEditionAndFitsTheVm() {
    spec.getCompute().cpus(2).memorySizeMb(1024).setGuaranteedCpus(2.0);
    assertUnprocessable("Enterprise", () -> prepare(core, null));

    VmPlacement enterprise = VmPlacementsForTests.withGuarantees(store);
    prepare(enterprise, null);
    spec.getCompute().setGuaranteedCpus(2.5);
    assertThrows(IllegalArgumentException.class, () -> prepare(enterprise, null));
    spec.getCompute().guaranteedCpus(null).setGuaranteedMemoryMb(1025L);
    assertThrows(IllegalArgumentException.class, () -> prepare(enterprise, null));
  }

  private static String size(int cpus, int memoryMb) {
    return "{\"compute\":{\"cpus\":" + cpus + ",\"memorySizeMb\":" + memoryMb + "}}";
  }

  @Test
  void aVmGrowsOnlyAsFarAsItsServerHasRoom() {
    NodeState node = node(null);
    cluster(List.of(node), List.of(), null);
    when(store.load(any(), any(), any()))
        .thenReturn(
            new ClusterState(
                List.of(node),
                List.of(),
                List.of(),
                Set.of(),
                false,
                new CapacityRules(1.0, null, 0, 0L, List.of())));
    when(store.share(grantId)).thenReturn(Optional.empty());
    vm.setTenantDatacenterGrantId(grantId);

    vm.setId(UUID.randomUUID());
    // A VM on no known server is not checked.
    core.checkSize(vm, size(1, 1024), size(1, 999_999));
    vm.setNodeId(node.id());
    core.checkSize(vm, size(1, 1024), size(1, 65536));
    assertThrows(
        NoNodeFitsException.class, () -> core.checkSize(vm, size(1, 1024), size(1, 65537)));
    verify(store, org.mockito.Mockito.times(2)).lockCapacityOfGrant(grantId);
  }
}
