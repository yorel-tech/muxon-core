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
package com.yorel.muxon.services.leases;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.approval.ApprovalsForTests;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class LeaseServiceTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID stackId = UUID.randomUUID();
  private final Instant tomorrow =
      Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
  private final LeaseStore store = mock(LeaseStore.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final LeasePolicy policy = mock(LeasePolicy.class);
  private final LeaseService service = service(policy);
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    vm.setId(UUID.randomUUID());
    vm.setStatus(VmStatus.ACTIVE);
    when(vms.findByIdAndTenantId(vm.getId(), tenantId)).thenReturn(Optional.of(vm));
  }

  @Test
  void withoutAPolicyTheDateIsOptionalAndUnlimited() {
    LeaseService core = service(null);
    Instant farAway = tomorrow.plus(3650, ChronoUnit.DAYS);

    assertNull(core.expiryOfNewVm(tenantId, null, null));
    assertEquals(farAway, core.expiryOfNewVm(tenantId, null, farAway));
    assertNull(core.view(lease(LeaseTarget.vm(vm.getId(), tenantId), tomorrow)).deletesAt());
  }

  @Test
  void aPolicyDecidesTheDateOfANewVmOrStack() {
    when(policy.onCreate(any(), eq(tenantId), any(), any())).thenReturn(tomorrow);

    assertEquals(tomorrow, service.expiryOfNewVm(tenantId, null, null));
    assertEquals(tomorrow, service.expiryOfNewStack(tenantId, null));
  }

  @Test
  void aDateInThePastIsRefused() {
    Instant past = Instant.now().minusSeconds(1);

    assertUnprocessable(() -> service.expiryOfNewVm(tenantId, null, past));
    assertUnprocessable(() -> service.expiryOfNewStack(tenantId, past));
    assertUnprocessable(() -> service.changeVm(tenantId, vm.getId(), past));
    verify(store, never()).save(any(), any(), any(), any());
  }

  @Test
  void aNewVmFollowsTheLeaseOfItsStack() {
    leaseOnStack(tomorrow);

    assertNull(service.expiryOfNewVm(tenantId, stackId, null));
    assertUnprocessable(() -> service.expiryOfNewVm(tenantId, stackId, tomorrow));
    verify(policy, never()).onCreate(any(), any(), any(), any());
  }

  @Test
  void anExpiredStackTakesNoNewVm() {
    leaseOnStack(Instant.now().minusSeconds(60));

    assertThrows(
        ActionNotAllowedException.class, () -> service.expiryOfNewVm(tenantId, stackId, null));
  }

  @Test
  void aVmInALeasedStackHasNoDateOfItsOwn() {
    vm.setStackId(stackId);
    leaseOnStack(tomorrow);

    assertThrows(
        ActionNotAllowedException.class, () -> service.changeVm(tenantId, vm.getId(), tomorrow));
  }

  @Test
  void aRefusalOfThePolicyChangesNothing() {
    doThrow(new IllegalStateException("too long"))
        .when(policy)
        .checkChange(any(), any(), any(), any());

    assertThrows(
        IllegalStateException.class, () -> service.changeVm(tenantId, vm.getId(), tomorrow));
    assertThrows(IllegalStateException.class, () -> service.changeVm(tenantId, vm.getId(), null));
    verify(store, never()).save(any(), any(), any(), any());
    verify(store, never()).delete(any());
  }

  @Test
  void aVmOfAnotherTenantIsNotFound() {
    assertThrows(
        EntityNotFoundException.class,
        () -> service.changeVm(UUID.randomUUID(), vm.getId(), tomorrow));
  }

  @Test
  void anExpiredVmMayNotRunWhileLeasesAreEnforced() {
    when(store.findEffective(vm.getId(), null))
        .thenReturn(
            Optional.of(
                lease(LeaseTarget.vm(vm.getId(), tenantId), Instant.now().minusSeconds(1))));

    when(policy.isEnforced()).thenReturn(true);
    assertThrows(ActionNotAllowedException.class, () -> service.requireNotExpired(vm));

    when(policy.isEnforced()).thenReturn(false);
    assertDoesNotThrow(() -> service.requireNotExpired(vm));
  }

  @Test
  void theLeaseOfAStackIsShownOnItsVms() {
    Lease ofStack = lease(LeaseTarget.stack(stackId, tenantId), tomorrow);
    UUID alone = UUID.randomUUID();
    Lease own = lease(LeaseTarget.vm(alone, tenantId), tomorrow);
    UUID none = UUID.randomUUID();
    when(store.findAll(any(), any())).thenReturn(List.of(ofStack, own));
    Map<UUID, UUID> stackByVm = new HashMap<>();
    stackByVm.put(vm.getId(), stackId);
    stackByVm.put(alone, null);
    stackByVm.put(none, null);

    assertEquals(Map.of(vm.getId(), ofStack, alone, own), service.ofVms(stackByVm));
  }

  private void leaseOnStack(Instant expiresAt) {
    LeaseTarget target = LeaseTarget.stack(stackId, tenantId);
    when(store.find(target)).thenReturn(Optional.of(lease(target, expiresAt)));
  }

  private static Lease lease(LeaseTarget target, Instant expiresAt) {
    Instant start = Instant.now().minus(30, ChronoUnit.DAYS);
    return new Lease(UUID.randomUUID(), target, expiresAt, start, null, 0, start);
  }

  private LeaseService service(LeasePolicy leasePolicy) {
    return new LeaseService(
        store,
        vms,
        mock(StackRepository.class),
        mock(IdpUserRepository.class),
        LeaseEnforcerTest.provider(leasePolicy));
  }

  private static void assertUnprocessable(org.junit.jupiter.api.function.Executable call) {
    assertEquals(422, assertThrows(ResponseStatusException.class, call).getStatusCode().value());
  }

  @Test
  void onlyMovingAnExistingDateLaterNeedsApproval() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    LeaseTarget target = LeaseTarget.vm(vm.getId(), tenantId);

    service.changeVm(tenantId, vm.getId(), tomorrow);
    when(store.find(target)).thenReturn(Optional.of(lease(target, tomorrow)));
    service.changeVm(tenantId, vm.getId(), tomorrow.minusSeconds(3600));
    assertTrue(gate.changes().isEmpty());

    Instant later = tomorrow.plus(5, ChronoUnit.DAYS);
    service.changeVm(tenantId, vm.getId(), later, "still testing");
    GovernedChange change = gate.only();
    assertEquals(GovernedChange.Kind.VM_LEASE_RENEW, change.kind());
    assertEquals(new GovernedChange.Renewal(tomorrow, later, 0), change.lease());
    assertEquals("still testing", change.note());
  }

  @Test
  void aHeldRenewalKeepsTheDate() {
    LeaseTarget target = LeaseTarget.vm(vm.getId(), tenantId);
    when(store.find(target)).thenReturn(Optional.of(lease(target, tomorrow)));
    service.setApprovals(ApprovalsForTests.holding());

    assertThrows(
        ApprovalsForTests.Held.class,
        () -> service.changeVm(tenantId, vm.getId(), tomorrow.plusSeconds(3600)));

    verify(store, never()).save(any(), any(), any(), any());
  }

  @Test
  void aRenewalThatThePolicyRefusesIsNotSentForApproval() {
    var gate = ApprovalsForTests.recording();
    service.setApprovals(gate.approvals());
    LeaseTarget target = LeaseTarget.vm(vm.getId(), tenantId);
    when(store.find(target)).thenReturn(Optional.of(lease(target, tomorrow)));
    doThrow(new IllegalStateException("too often"))
        .when(policy)
        .checkChange(any(), any(), any(), any());

    assertThrows(
        IllegalStateException.class,
        () -> service.changeVm(tenantId, vm.getId(), tomorrow.plusSeconds(3600)));

    assertTrue(gate.changes().isEmpty());
  }
}
