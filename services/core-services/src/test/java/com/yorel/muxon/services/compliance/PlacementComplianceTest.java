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
package com.yorel.muxon.services.compliance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComplianceFix;
import com.yorel.muxon.api.model.MoveReadinessState;
import com.yorel.muxon.api.model.NoncompliantVm;
import com.yorel.muxon.api.model.NoncompliantVm.CauseEnum;
import com.yorel.muxon.api.model.NoncompliantVm.StateEnum;
import com.yorel.muxon.api.model.NoncompliantVmList;
import com.yorel.muxon.api.model.VmMoveCreateRequest;
import com.yorel.muxon.api.model.VmMoveCreateRequest.WhenEnum;
import com.yorel.muxon.api.model.VmMoveInfo;
import com.yorel.muxon.api.model.VmMoveState;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.placement.Compliance.Break;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.NodeState;
import com.yorel.muxon.db.placement.PlacementRequest;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.SettledVm;
import com.yorel.muxon.db.placement.PolicyRule;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.placement.VmTraits;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.compliance.BreakStore.Cause;
import com.yorel.muxon.services.compliance.BreakStore.Key;
import com.yorel.muxon.services.compliance.BreakStore.Known;
import com.yorel.muxon.services.moves.VmMoveService;
import com.yorel.muxon.services.moves.VmMoveService.WantedMove;
import com.yorel.muxon.services.placement.PlacementPolicy;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

class PlacementComplianceTest {

  private static final Instant SINCE = Instant.parse("2027-01-01T10:00:00Z");

  private final UUID datacenterId = UUID.randomUUID();
  private final UUID outside = UUID.randomUUID();
  private final DatacenterRepository datacenters = mock(DatacenterRepository.class);
  private final PlacementStore store = mock(PlacementStore.class);
  private final BreakStore breaks = mock(BreakStore.class);
  private final VmMoveService moves = mock(VmMoveService.class);
  private final PlacementPolicy policies = mock(PlacementPolicy.class);

  @SuppressWarnings("unchecked")
  private final ObjectProvider<PlacementPolicy> edition = mock(ObjectProvider.class);

  private final PlacementCompliance compliance =
      new PlacementCompliance(datacenters, store, breaks, moves, edition);

  private final NodeState a = node("pve1");
  private final NodeState b = node("pve2");
  private final GroupRule apart =
      new GroupRule(UUID.randomUUID(), "db", GroupRule.Kind.APART, Strength.REQUIRED);
  private final PlacementRequest db1 = vm("db-1", 1024, apart, null);
  private final PlacementRequest db2 = vm("db-2", 2048, apart, null);
  private final PlacementRequest windows = vm("win", 1024, null, "windows");

  private static NodeState node(String name) {
    return new NodeState(UUID.randomUUID(), name, true, 65536, 8, null, null, null, null, 0, 0, 0);
  }

  private static PlacementRequest vm(String name, long memory, GroupRule group, String os) {
    return new PlacementRequest(
        UUID.randomUUID(),
        name,
        memory,
        1,
        new VmTraits(os, UUID.randomUUID(), null, Set.of()),
        group,
        null,
        List.of(),
        Set.of());
  }

  private SettledVm on(NodeState node, PlacementRequest vm) {
    return new SettledVm(
        vm.vmId(), vm.name(), UUID.randomUUID(), "acme", node.id(), node.name(), vm.traits());
  }

  @BeforeEach
  void prepare() {
    when(datacenters.existsById(datacenterId)).thenReturn(true);
    when(store.nodesOfDatacenter(datacenterId)).thenReturn(List.of(a, b));
    when(store.settledVms(datacenterId))
        .thenReturn(List.of(on(a, db1), on(a, db2), on(a, windows)));
    when(store.requests(any())).thenReturn(List.of(db1, db2, windows));
    when(store.policiesOf(datacenterId))
        .thenReturn(
            List.of(
                new PolicyRule(
                    UUID.randomUUID(),
                    "licensed",
                    UUID.randomUUID(),
                    Set.of(b.id()),
                    PolicyRule.Effect.RUN_ON,
                    Strength.PREFERRED,
                    false,
                    Set.of("windows"),
                    Set.of(),
                    Set.of(),
                    Set.of())));
    when(breaks.mobility(datacenterId)).thenReturn(Map.of());
    when(breaks.datacentersWithRules()).thenReturn(List.of(datacenterId));
    when(breaks.remember(eq(datacenterId), any()))
        .thenAnswer(
            call -> {
              Map<UUID, List<Break>> found = call.getArgument(1);
              Map<Key, Known> known = new HashMap<>();
              found.forEach(
                  (id, all) ->
                      all.forEach(
                          one ->
                              known.put(
                                  Key.of(id, one),
                                  new Known(SINCE, Cause.MOVED_OUTSIDE, outside))));
              return known;
            });
    when(moves.list(datacenterId))
        .thenReturn(
            List.of(
                new VmMoveInfo()
                    .id(outside)
                    .vmId(db1.vmId())
                    .state(VmMoveState.DONE)
                    .requestedBy("ann@pam")));
  }

  private void enterprise(boolean maySeePolicies) {
    when(edition.getIfAvailable()).thenReturn(policies);
    when(policies.maySeePolicies()).thenReturn(maySeePolicies);
  }

  private List<String> names(NoncompliantVmList list) {
    return list.getItems().stream().map(NoncompliantVm::getVmName).toList();
  }

  @Test
  void coreListsGroupsWithWhoMovedTheVm() {
    NoncompliantVmList list = compliance.list(datacenterId, false);

    assertEquals(List.of("db-1"), names(list));
    NoncompliantVm vm = list.getItems().getFirst();
    assertEquals(StateEnum.NOT_COMPLIANT, vm.getState());
    assertEquals(CauseEnum.MOVED_OUTSIDE, vm.getCause());
    assertEquals("ann@pam", vm.getOutsideMove().getRequestedBy());
    assertEquals("pve1", vm.getNode().getName());
    assertNull(vm.getFix());
    verify(moves, never()).plan(any(), any());
    verify(store, never()).policiesOf(any());
  }

  @Test
  void policiesAreForThoseWhoMaySeeThem() {
    enterprise(false);
    assertEquals(List.of("db-1"), names(compliance.list(datacenterId, false)));

    enterprise(true);
    NoncompliantVmList list = compliance.list(datacenterId, false);
    assertEquals(List.of("db-1", "win"), names(list));
    assertEquals(StateEnum.PREFERENCE_NOT_MET, list.getItems().getLast().getState());
  }

  @Test
  void aVmThatIsOnItsWayNeedsNoOtherFix() {
    VmMoveInfo open =
        new VmMoveInfo().id(UUID.randomUUID()).vmId(db1.vmId()).state(VmMoveState.RUNNING);
    when(moves.list(datacenterId)).thenReturn(List.of(open));

    NoncompliantVm vm = compliance.list(datacenterId, true).getItems().getFirst();

    assertEquals(open, vm.getOpenMove());
    assertNull(vm.getFix());
    verify(moves).plan(datacenterId, List.of());
  }

  @Test
  void theListIsThereWhenTheHypervisorIsNot() {
    when(moves.plan(any(), any())).thenThrow(new IllegalStateException("No answer"));

    NoncompliantVmList list = compliance.list(datacenterId, true);

    assertEquals("No answer", list.getFixError());
    assertEquals(1, list.getItems().size());
  }

  @Test
  void fixesWhatItCanAndSaysWhyItCannotFixTheRest() {
    enterprise(true);
    when(moves.plan(eq(datacenterId), any()))
        .thenReturn(
            Map.of(
                db1.vmId(),
                new ComplianceFix().state(MoveReadinessState.WHEN_STOPPED),
                windows.vmId(),
                new ComplianceFix()
                    .state(MoveReadinessState.NEVER)
                    .reasons(List.of("It has a snapshot."))));
    VmMoveInfo started = new VmMoveInfo().id(UUID.randomUUID());
    when(moves.move(eq(datacenterId), any())).thenReturn(started);

    var results =
        compliance.fix(datacenterId, List.of(db1.vmId(), db2.vmId(), windows.vmId(), db1.vmId()));

    assertEquals(3, results.size());
    assertEquals(started, results.getFirst().getMove());
    assertEquals("The VM does not break a rule in this datacenter.", results.get(1).getError());
    assertEquals("It has a snapshot.", results.get(2).getError());
    ArgumentCaptor<VmMoveCreateRequest> asked = ArgumentCaptor.forClass(VmMoveCreateRequest.class);
    verify(moves).move(eq(datacenterId), asked.capture());
    assertEquals(WhenEnum.WHEN_STOPPED, asked.getValue().getWhen());
    assertEquals(db1.vmId(), asked.getValue().getVmId());
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<WantedMove>> wanted = ArgumentCaptor.forClass(List.class);
    verify(moves).plan(eq(datacenterId), wanted.capture());
    assertEquals(
        Set.of(new WantedMove(db1.vmId(), null, null), new WantedMove(windows.vmId(), null, 1)),
        Set.copyOf(wanted.getValue()));
  }

  @Test
  void aMoveThatIsRefusedAtTheLastMomentIsReported() {
    when(moves.plan(eq(datacenterId), any()))
        .thenReturn(Map.of(db1.vmId(), new ComplianceFix().state(MoveReadinessState.NOW)));
    when(moves.move(any(), any())).thenThrow(new IllegalStateException("It has a move already."));

    assertEquals(
        "It has a move already.",
        compliance.fix(datacenterId, List.of(db1.vmId())).getFirst().getError());
  }

  @Test
  void anUnknownDatacenterIsNotFound() {
    assertThrows(EntityNotFoundException.class, () -> compliance.list(UUID.randomUUID(), false));
  }

  @Test
  void alertsAboutRequiredRulesAfterAWhile() {
    enterprise(false);
    ComplianceAlerts alerts = new ComplianceAlerts(compliance);

    assertEquals(List.of(), alerts.current(SINCE.plusSeconds(299)));
    List<AlertCondition> conditions = alerts.current(SINCE.plusSeconds(301));

    assertEquals(1, conditions.size());
    assertEquals(db1.vmId(), conditions.getFirst().resourceId());
    assertEquals(
        "VM db-1 is on server pve1, which breaks the placement group \"db\"",
        conditions.getFirst().message());
  }
}
