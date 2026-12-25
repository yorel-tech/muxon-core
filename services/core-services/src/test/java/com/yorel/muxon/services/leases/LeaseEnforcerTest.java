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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.leases.LeaseStore.LeasedVm;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class LeaseEnforcerTest {

  private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
  private static final Duration WEEK = Duration.ofDays(7);
  private static final Duration DAY = Duration.ofDays(1);

  private final UUID tenantId = UUID.randomUUID();
  private final LeaseTarget vm = LeaseTarget.vm(UUID.randomUUID(), tenantId);
  private final LeaseTarget stack = LeaseTarget.stack(UUID.randomUUID(), tenantId);
  private final LeaseStore store = mock(LeaseStore.class);
  private final VmsService vms = mock(VmsService.class);
  private final StackService stacks = mock(StackService.class);
  private final LeasePolicy policy = mock(LeasePolicy.class);
  private final LeaseEnforcer enforcer =
      new LeaseEnforcer(
          store, vms, stacks, provider(policy), List.of(WEEK, DAY), Duration.ofMinutes(10));

  static ObjectProvider<LeasePolicy> provider(LeasePolicy policy) {
    return new ObjectProvider<>() {
      @Override
      public Stream<LeasePolicy> stream() {
        return Stream.ofNullable(policy);
      }

      @Override
      public LeasePolicy getObject() {
        return policy;
      }

      @Override
      public LeasePolicy getIfAvailable() {
        return policy;
      }
    };
  }

  @Test
  void warningsAreDueAWeekAndADayBefore() {
    Instant set = NOW.minus(Duration.ofDays(30));

    assertEquals(Optional.empty(), due(NOW.plus(WEEK).plusSeconds(1), set));
    assertEquals(Optional.of(WEEK), due(NOW.plus(WEEK), set));
    assertEquals(Optional.of(WEEK), due(NOW.plus(DAY).plusSeconds(1), set));
    assertEquals(Optional.of(DAY), due(NOW.plus(DAY), set));
  }

  @Test
  void aWarningThatWasDueWhenTheDateWasSetIsNotSent() {
    assertEquals(Optional.empty(), due(NOW.plus(Duration.ofDays(3)), NOW.minusSeconds(60)));
    assertEquals(Optional.empty(), due(NOW.plus(Duration.ofHours(5)), NOW.minusSeconds(60)));
  }

  @Test
  void anExpiredVmIsStoppedAndKept() {
    Lease lease = expired(vm, Duration.ofDays(400));
    when(policy.isEnforced()).thenReturn(true);
    when(store.findVmsToStop(eq(vm), any(), any()))
        .thenReturn(List.of(new LeasedVm(vm.id(), tenantId)));

    enforcer.run(NOW);

    verify(vms).stopVm(tenantId, vm.id());
    verify(store)
        .queueNotice(lease.id(), LeaseEnforcer.EXPIRED, lease.expiresAt(), Duration.ZERO, NOW);
    verify(vms, never()).deleteVm(any(), any());
  }

  @Test
  void nothingIsStoppedOrDeletedWhileLeasesAreNotEnforced() {
    expired(vm, Duration.ofDays(400));
    when(policy.isEnforced()).thenReturn(false);
    when(policy.deletesAt(any())).thenReturn(NOW.minus(DAY));

    enforcer.run(NOW);

    verifyNoInteractions(vms, stacks);
    verify(store, never()).queueNotice(any(), any(), any(), any(), any());
  }

  @Test
  void deletionIsAnnouncedADayBefore() {
    Lease lease = expired(vm, Duration.ofDays(6));
    Instant deletesAt = NOW.plus(DAY);
    when(policy.isEnforced()).thenReturn(true);
    when(policy.deletesAt(lease)).thenReturn(deletesAt);

    enforcer.run(NOW);

    verify(store).queueNotice(lease.id(), LeaseEnforcer.DELETING, deletesAt, DAY, NOW);
    verify(vms, never()).deleteVm(any(), any());
  }

  @Test
  void anOverdueDeletionStillGetsAFullDayOfWarning() {
    Lease lease = expired(vm, Duration.ofDays(400));
    Instant deletesAt = NOW.minus(DAY);
    when(policy.isEnforced()).thenReturn(true);
    when(policy.deletesAt(lease)).thenReturn(deletesAt);
    when(store.findVmsToDelete(eq(vm), any(), any()))
        .thenReturn(List.of(new LeasedVm(vm.id(), tenantId)));

    enforcer.run(NOW);
    verify(store).queueNotice(lease.id(), LeaseEnforcer.DELETING, NOW.plus(DAY), DAY, NOW);

    when(store.findAnnouncedDeletion(lease.id(), deletesAt)).thenReturn(Optional.of(NOW.plus(DAY)));
    enforcer.run(NOW.plus(DAY).minusSeconds(1));
    verify(vms, never()).deleteVm(any(), any());

    enforcer.run(NOW.plus(DAY));
    verify(vms).deleteVm(tenantId, vm.id());
  }

  @Test
  void aStackIsDeletedAfterItsLastVm() {
    Lease lease = expired(stack, WEEK);
    UUID member = UUID.randomUUID();
    when(policy.isEnforced()).thenReturn(true);
    when(policy.deletesAt(lease)).thenReturn(NOW);
    when(store.findAnnouncedDeletion(lease.id(), NOW)).thenReturn(Optional.of(NOW));
    when(store.findVmsToDelete(eq(stack), any(), any()))
        .thenReturn(List.of(new LeasedVm(member, tenantId)))
        .thenReturn(List.of());
    when(stacks.hasActiveVms(stack.id())).thenReturn(true).thenReturn(false);

    enforcer.run(NOW);
    verify(vms).deleteVm(tenantId, member);
    verify(stacks, never()).delete(any());

    enforcer.run(NOW);
    verify(stacks).delete(stack.id());
  }

  @Test
  void oneVmThatFailsDoesNotHoldUpTheOthers() {
    expired(stack, DAY);
    UUID broken = UUID.randomUUID();
    UUID fine = UUID.randomUUID();
    when(policy.isEnforced()).thenReturn(true);
    when(store.findVmsToStop(eq(stack), any(), any()))
        .thenReturn(List.of(new LeasedVm(broken, tenantId), new LeasedVm(fine, tenantId)));
    when(vms.stopVm(tenantId, broken)).thenThrow(new IllegalStateException("no worker"));

    enforcer.run(NOW);

    verify(vms).stopVm(tenantId, fine);
  }

  private Optional<Duration> due(Instant expiresAt, Instant setAt) {
    return enforcer.dueWarning(lease(vm, expiresAt, setAt), NOW);
  }

  private Lease expired(LeaseTarget target, Duration ago) {
    Lease lease = lease(target, NOW.minus(ago), NOW.minus(ago).minus(WEEK));
    when(store.findExpiringBefore(any())).thenReturn(List.of(lease));
    return lease;
  }

  private static Lease lease(LeaseTarget target, Instant expiresAt, Instant setAt) {
    return new Lease(UUID.randomUUID(), target, expiresAt, setAt, null, 0, setAt);
  }
}
