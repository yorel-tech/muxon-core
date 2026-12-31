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

import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Sets, changes, removes and looks up the expiry dates of VMs and stacks. */
@Service
public class LeaseService {

  private final LeaseStore store;
  private final VmRepository vms;
  private final StackRepository stacks;
  private final IdpUserRepository users;
  private final LeasePolicy policy;

  public LeaseService(
      LeaseStore store,
      VmRepository vms,
      StackRepository stacks,
      IdpUserRepository users,
      ObjectProvider<LeasePolicy> policy) {
    this.store = store;
    this.vms = vms;
    this.stacks = stacks;
    this.users = users;
    this.policy = policy.getIfAvailable(() -> LeasePolicy.NONE);
  }

  private Approvals approvals = Approvals.NONE;

  @Autowired
  void setApprovals(Approvals approvals) {
    this.approvals = approvals;
  }

  /** A lease as the API shows it. {@code deletesAt} is null when nothing is deleted. */
  public record LeaseView(Lease lease, boolean expired, Instant deletesAt) {}

  public LeaseView view(Lease lease) {
    return new LeaseView(lease, lease.isExpired(Instant.now()), policy.deletesAt(lease));
  }

  /**
   * The date a new VM gets, or null for none. Call it before anything is saved, because it refuses
   * dates that are not allowed and stacks that have expired.
   */
  public Instant expiryOfNewVm(UUID tenantId, UUID stackId, Instant requested) {
    Instant now = Instant.now();
    requireFuture(requested, now);
    Optional<Lease> stackLease =
        stackId == null ? Optional.empty() : store.find(LeaseTarget.stack(stackId, tenantId));
    if (stackLease.isPresent()) {
      if (stackLease.get().isExpired(now)) {
        throw new ActionNotAllowedException(
            "The stack has expired. Renew it before adding a VM to it.");
      }
      if (requested != null) {
        throw unprocessable("The VM follows the expiry date of its stack and cannot have its own");
      }
      return null;
    }
    return truncate(policy.onCreate(LeaseTarget.Kind.VM, tenantId, requested, now));
  }

  /** The date a new stack gets, or null for none. */
  public Instant expiryOfNewStack(UUID tenantId, Instant requested) {
    Instant now = Instant.now();
    requireFuture(requested, now);
    return truncate(policy.onCreate(LeaseTarget.Kind.STACK, tenantId, requested, now));
  }

  /** Stores the date of a VM or stack that was just created in the same transaction. */
  @Transactional
  public void created(LeaseTarget target, Instant expiresAt) {
    if (expiresAt == null) {
      return;
    }
    vms.flush(); // The new row must be there for the foreign key.
    store.save(target, expiresAt, currentUserId(), Instant.now());
  }

  /** Sets the date of a VM, or removes it when {@code expiresAt} is null. */
  @Transactional
  public Optional<Lease> changeVm(UUID tenantId, UUID vmId, Instant expiresAt) {
    return changeVm(tenantId, vmId, expiresAt, null);
  }

  /**
   * @param note what the user wrote for whoever approves the change, or null
   */
  @Transactional
  public Optional<Lease> changeVm(UUID tenantId, UUID vmId, Instant expiresAt, String note) {
    VmEntity vm =
        vms.findByIdAndTenantId(vmId, tenantId)
            .orElseThrow(() -> new com.yorel.muxon.common.EntityNotFoundException("VM not found"));
    if (vm.getStatus() == com.yorel.muxon.api.enums.VmStatus.DELETED
        || vm.getStatus() == com.yorel.muxon.api.enums.VmStatus.DELETING) {
      throw new ActionNotAllowedException("The VM is deleted");
    }
    if (vm.getStackId() != null
        && store.find(LeaseTarget.stack(vm.getStackId(), tenantId)).isPresent()) {
      throw new ActionNotAllowedException(
          "The VM follows the expiry date of its stack. Change the date of the stack.");
    }
    return change(LeaseTarget.vm(vmId, tenantId), vm.getName(), expiresAt, note);
  }

  /** Sets the date of a stack and so of all its VMs, or removes it. */
  @Transactional
  public Optional<Lease> changeStack(
      UUID tenantId, UUID datacenterId, UUID stackId, Instant expiresAt) {
    return changeStack(tenantId, datacenterId, stackId, expiresAt, null);
  }

  /**
   * @param note what the user wrote for whoever approves the change, or null
   */
  @Transactional
  public Optional<Lease> changeStack(
      UUID tenantId, UUID datacenterId, UUID stackId, Instant expiresAt, String note) {
    StackEntity stack =
        stacks
            .findById(stackId)
            .filter(s -> s.getTenantDatacenterGrant().getTenant().getId().equals(tenantId))
            .filter(s -> s.getTenantDatacenterGrant().getDatacenter().getId().equals(datacenterId))
            .orElseThrow(
                () -> new com.yorel.muxon.common.EntityNotFoundException("Stack not found"));
    if (stack.getStatus() == StackEntity.StackStatus.DELETING) {
      throw new ActionNotAllowedException("The stack is being deleted");
    }
    Optional<Lease> changed =
        change(LeaseTarget.stack(stackId, tenantId), stack.getName(), expiresAt, note);
    if (changed.isPresent()) {
      store.deleteOfVmsInStack(stackId);
    }
    return changed;
  }

  /**
   * Gives a date to every VM and stack of a tenant that has none. For an edition whose
   * administrators apply rules to what already exists.
   *
   * @return how many VMs and stacks got a date
   */
  @Transactional
  public int setWhereMissing(UUID tenantId, Instant expiresAt) {
    Instant now = Instant.now();
    requireFuture(expiresAt, now);
    return store.saveWhereMissing(tenantId, truncate(expiresAt), currentUserId(), now);
  }

  private Optional<Lease> change(LeaseTarget target, String name, Instant requested, String note) {
    Instant now = Instant.now();
    requireFuture(requested, now);
    Instant expiresAt = truncate(requested);
    Lease current = store.find(target).orElse(null);
    policy.checkChange(target, current, expiresAt, now);
    if (expiresAt == null) {
      store.delete(target);
      return Optional.empty();
    }
    if (current != null && expiresAt.isAfter(current.expiresAt())) {
      approvals.admit(
          new GovernedChange(
              target.kind() == LeaseTarget.Kind.VM
                  ? GovernedChange.Kind.VM_LEASE_RENEW
                  : GovernedChange.Kind.STACK_LEASE_RENEW,
              target.tenantId(),
              null,
              target.id(),
              name,
              List.of(),
              new GovernedChange.Renewal(current.expiresAt(), expiresAt, current.renewals()),
              null,
              note));
    }
    store.save(target, expiresAt, currentUserId(), now);
    return store.find(target);
  }

  /** Refuses to run a VM that has expired, which the lease job would stop again. */
  public void requireNotExpired(VmEntity vm) {
    boolean expired =
        store
            .findEffective(vm.getId(), vm.getStackId())
            .filter(lease -> lease.isExpired(Instant.now()))
            .isPresent();
    if (expired && policy.isEnforced()) {
      throw new ActionNotAllowedException("The VM has expired. Renew it before you run it.");
    }
  }

  /** The lease that each of these VMs follows, by VM ID. The key's value is its stack or null. */
  public Map<UUID, Lease> ofVms(Map<UUID, UUID> stackByVm) {
    List<UUID> stackIds =
        stackByVm.values().stream().filter(java.util.Objects::nonNull).distinct().toList();
    Map<UUID, Lease> byTarget = byTarget(store.findAll(stackByVm.keySet(), stackIds));
    Map<UUID, Lease> result = new HashMap<>();
    stackByVm.forEach(
        (vmId, stackId) -> {
          Lease lease = stackId == null ? null : byTarget.get(stackId);
          if (lease == null) {
            lease = byTarget.get(vmId);
          }
          if (lease != null) {
            result.put(vmId, lease);
          }
        });
    return result;
  }

  public Map<UUID, Lease> ofStacks(Collection<UUID> stackIds) {
    return byTarget(store.findAll(List.of(), stackIds));
  }

  private static Map<UUID, Lease> byTarget(List<Lease> leases) {
    Map<UUID, Lease> result = new HashMap<>();
    leases.forEach(lease -> result.put(lease.target().id(), lease));
    return result;
  }

  private UUID currentUserId() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
      return null;
    }
    return users.findByExternalId(user.id()).stream()
        .findFirst()
        .map(IdpUserEntity::getId)
        .orElse(null);
  }

  private static void requireFuture(Instant requested, Instant now) {
    if (requested != null && !requested.isAfter(now)) {
      throw unprocessable("The expiry date must be in the future");
    }
  }

  /** The database keeps microseconds; a finer value would never equal what is read back. */
  private static Instant truncate(Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.SECONDS);
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
