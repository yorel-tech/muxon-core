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

import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.VmsService;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Queues the warnings that are due, stops what has expired and deletes what the policy says. */
@Service
public class LeaseEnforcer {

  static final String EXPIRING = "EXPIRING";
  static final String EXPIRED = "EXPIRED";
  static final String DELETING = "DELETING";

  private static final Logger log = LoggerFactory.getLogger(LeaseEnforcer.class);
  private static final Duration DELETION_WARNING = Duration.ofDays(1);

  private final LeaseStore store;
  private final VmsService vms;
  private final StackService stacks;
  private final LeasePolicy policy;
  private final List<Duration> warnBefore;
  private final Duration retryAfter;

  public LeaseEnforcer(
      LeaseStore store,
      VmsService vms,
      StackService stacks,
      ObjectProvider<LeasePolicy> policy,
      @Value("${muxon.leases.warn-before:7d,1d}") List<Duration> warnBefore,
      @Value("${muxon.leases.retry-after:10m}") Duration retryAfter) {
    this.store = store;
    this.vms = vms;
    this.stacks = stacks;
    this.policy = policy.getIfAvailable(() -> LeasePolicy.NONE);
    this.warnBefore = warnBefore.stream().sorted().toList();
    this.retryAfter = retryAfter;
  }

  public void run(Instant now) {
    store.deleteOfDeletedTargets();
    Duration longest = warnBefore.stream().max(Comparator.naturalOrder()).orElse(Duration.ZERO);
    boolean enforced = policy.isEnforced();
    for (Lease lease : store.findExpiringBefore(now.plus(longest).plusSeconds(1))) {
      try {
        if (!lease.isExpired(now)) {
          dueWarning(lease, now)
              .ifPresent(
                  lead -> store.queueNotice(lease.id(), EXPIRING, lease.expiresAt(), lead, now));
        } else if (enforced) {
          expire(lease, now);
        }
      } catch (RuntimeException e) {
        log.warn("Lease of {} {} was not handled", lease.target().kind(), lease.target().id(), e);
      }
    }
  }

  /**
   * The warning that is due. One that was already due when the date was set is not sent, and after
   * an outage only the latest is.
   */
  Optional<Duration> dueWarning(Lease lease, Instant now) {
    return warnBefore.stream()
        .filter(lead -> !now.isBefore(lease.expiresAt().minus(lead)))
        .findFirst()
        .filter(lead -> lease.expiresAt().minus(lead).isAfter(lease.setAt()));
  }

  private void expire(Lease lease, Instant now) {
    store.queueNotice(lease.id(), EXPIRED, lease.expiresAt(), Duration.ZERO, now);
    forEach("stop", store.findVmsToStop(lease.target(), now, retryAfter), vms::stopVm);

    Instant deletesAt = policy.deletesAt(lease);
    if (deletesAt == null || now.isBefore(deletesAt.minus(DELETION_WARNING))) {
      return;
    }
    // Nothing is deleted without a full day of warning, also when the job did not run for a while.
    Instant announced = store.findAnnouncedDeletion(lease.id(), deletesAt).orElse(null);
    if (announced == null) {
      Instant earliest = now.plus(DELETION_WARNING);
      Instant deletion = deletesAt.isAfter(earliest) ? deletesAt : earliest;
      store.queueNotice(lease.id(), DELETING, deletion, DELETION_WARNING, now);
      return;
    }
    if (now.isBefore(announced)) {
      return;
    }
    forEach("delete", store.findVmsToDelete(lease.target(), now, retryAfter), vms::deleteVm);
    if (lease.target().kind() == LeaseTarget.Kind.STACK
        && !stacks.hasActiveVms(lease.target().id())) {
      stacks.delete(lease.target().id());
    }
  }

  private static void forEach(
      String what, List<LeaseStore.LeasedVm> found, BiConsumer<UUID, UUID> action) {
    for (LeaseStore.LeasedVm vm : found) {
      try {
        action.accept(vm.tenantId(), vm.id());
        log.info("Expired VM {}: {} requested", vm.id(), what);
      } catch (RuntimeException e) {
        log.warn("Expired VM {}: {} failed: {}", vm.id(), what, e.getMessage());
      }
    }
  }
}
