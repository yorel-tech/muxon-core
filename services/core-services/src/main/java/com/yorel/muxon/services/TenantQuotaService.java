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

import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.ResourceLimits;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.placement.GrantShare;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.capacity.CapacityText;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.web.exceptions.CapacityException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Enforces the resource limits on a tenant's datacenter grant.
 *
 * <p>Usage is the sum of the sizes requested for the grant's VMs, as stored in each VM's spec. A
 * limit that is not set is unlimited; a limit of 0 allows nothing.
 */
@Service
public class TenantQuotaService {

  private static final long MB_PER_GB = 1024L;

  /** For sums of fractions of a CPU. */
  private static final double ROUNDING = 1e-6;

  private final VmRepository vmRepository;
  private final ObjectMapper objectMapper;

  @PersistenceContext private EntityManager entityManager;

  public TenantQuotaService(VmRepository vmRepository, ObjectMapper objectMapper) {
    this.vmRepository = vmRepository;
    this.objectMapper = objectMapper;
  }

  /** Resources used by a set of VMs. Storage is also split by class where a class was requested. */
  public record Usage(
      long vms,
      long cpus,
      long memoryMb,
      long storageMb,
      Map<String, Long> storageMbByClass,
      Map<String, Integer> devicesByType) {}

  /**
   * Checks that one more VM of the given size fits within the grant's limits.
   *
   * <p>Locks the grant row until the caller's transaction ends, so the caller must insert the VM in
   * that same transaction. Concurrent creates then see each other's usage.
   *
   * @throws QuotaExceededException if any limit would be exceeded
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void checkVmFits(UUID grantId, VmSpec requestedSpec) {
    checkVmsFit(grantId, List.of(requestedSpec != null ? requestedSpec : new VmSpec()));
  }

  /** Like {@link #checkVmFits}, for several VMs that are inserted together. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void checkVmsFit(UUID grantId, List<VmSpec> requestedSpecs) {
    TenantDatacenterGrantEntity grant = lockGrant(grantId);
    check(grantId, grant, sum(requestedSpecs));
    checkGuarantees(grant, List.of(), requestedSpecs);
  }

  /** What is guaranteed to the tenant, and how its VMs share it. */
  public static GrantShare shareOf(TenantDatacenterGrantEntity grant) {
    Map<String, Object> limits = grant.getLimits() == null ? Map.of() : grant.getLimits();
    Long maxMemoryGb = limit(limits, "maxMemoryGb");
    return new GrantShare(
        grant.getId(),
        grant.getGuaranteedCpuPercent(),
        grant.getGuaranteedMemoryPercent(),
        limit(limits, "maxCpus"),
        maxMemoryGb == null ? null : maxMemoryGb * MB_PER_GB);
  }

  private static Long limit(Map<String, Object> limits, String name) {
    return limits.get(name) instanceof Number number ? number.longValue() : null;
  }

  /** The guarantee of a VM with this spec. */
  public static Guarantee guaranteeOf(GrantShare share, VmSpec spec) {
    ComputeSpec compute = spec == null ? null : spec.getCompute();
    return compute == null
        ? Guarantee.NONE
        : Guarantee.of(
            share,
            (int) orZero(compute.getCpus()),
            orZero(compute.getMemorySizeMb()),
            compute.getGuaranteedCpus(),
            compute.getGuaranteedMemoryMb());
  }

  private static Guarantee guaranteesOf(GrantShare share, List<VmSpec> specs) {
    return specs.stream()
        .map(spec -> guaranteeOf(share, spec))
        .reduce(Guarantee.NONE, Guarantee::plus);
  }

  /** What the VMs of a tenant have guaranteed together. */
  @Transactional(readOnly = true)
  public Guarantee guaranteesUsed(GrantShare share) {
    return guaranteesOf(share, countedSpecs(share.grantId()));
  }

  private void checkGuarantees(
      TenantDatacenterGrantEntity grant, List<VmSpec> before, List<VmSpec> after) {
    GrantShare share = shareOf(grant);
    Guarantee growth = guaranteesOf(share, after).minus(guaranteesOf(share, before));
    if (growth.cpus() <= ROUNDING && growth.memoryMb() <= 0) {
      return;
    }
    Guarantee left = share.amount().minus(guaranteesUsed(share));
    List<String> exceeded = new ArrayList<>();
    if (growth.cpus() > ROUNDING && growth.cpus() > left.cpus() + ROUNDING) {
      exceeded.add(CapacityText.cpus(left.cpus()));
    }
    if (growth.memoryMb() > 0 && growth.memoryMb() > left.memoryMb()) {
      exceeded.add(CapacityText.memory(left.memoryMb()));
    }
    if (!exceeded.isEmpty()) {
      throw new CapacityException(
          CapacityException.GUARANTEE_EXCEEDED,
          "This is more than what is left of the capacity guaranteed to the tenant: "
              + String.join(" and ", exceeded)
              + ". Lower the guarantee of this or another VM.");
    }
  }

  /**
   * Lowers the guarantee of a VM that exists already to what is left, because it cannot be refused.
   * Holds the limits like {@link #checkVmFits}.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void fitGuarantee(UUID grantId, VmSpec spec) {
    GrantShare share = shareOf(lockGrant(grantId));
    Guarantee wanted = guaranteeOf(share, spec);
    Guarantee left = share.amount().minus(guaranteesUsed(share)).or(Guarantee.NONE);
    if (wanted.cpus() > left.cpus() + ROUNDING) {
      spec.getCompute().setGuaranteedCpus(left.cpus());
    }
    if (wanted.memoryMb() > left.memoryMb()) {
      spec.getCompute().setGuaranteedMemoryMb(left.memoryMb());
    }
  }

  /** Fails if adding {@code requested} to what the grant uses would exceed one of its limits. */
  private void check(UUID grantId, TenantDatacenterGrantEntity grant, Usage requested) {
    boolean hasLimits = grant.getLimits() != null && !grant.getLimits().isEmpty();
    // Devices are scarce, so without a limit a tenant gets none.
    if (!hasLimits && requested.devicesByType().isEmpty()) {
      return;
    }

    ResourceLimits limits =
        hasLimits
            ? objectMapper.convertValue(grant.getLimits(), ResourceLimits.class)
            : new ResourceLimits();
    Usage used = getUsage(grantId);

    Map<String, String> violations = new LinkedHashMap<>();
    checkCount(violations, "maxVms", "VMs", limits.getMaxVms(), used.vms(), requested.vms());
    checkCount(violations, "maxCpus", "vCPUs", limits.getMaxCpus(), used.cpus(), requested.cpus());
    checkSize(
        violations,
        "maxMemoryGb",
        "memory",
        limits.getMaxMemoryGb(),
        used.memoryMb(),
        requested.memoryMb());
    checkSize(
        violations,
        "maxStorageGb",
        "storage",
        limits.getMaxStorageGb(),
        used.storageMb(),
        requested.storageMb());
    if (limits.getStorageClassLimitsGb() != null) {
      requested
          .storageMbByClass()
          .forEach(
              (storageClass, requestedMb) ->
                  checkSize(
                      violations,
                      "storageClassLimitsGb." + storageClass,
                      "storage in class " + storageClass,
                      limits.getStorageClassLimitsGb().get(storageClass),
                      used.storageMbByClass().getOrDefault(storageClass, 0L),
                      requestedMb));
    }
    requested
        .devicesByType()
        .forEach(
            (type, count) ->
                checkCount(
                    violations,
                    "devices." + type,
                    "devices of the type " + type,
                    limits.getDevices() == null ? 0 : limits.getDevices().getOrDefault(type, 0),
                    used.devicesByType().getOrDefault(type, 0),
                    count));
    if (!violations.isEmpty()) {
      throw new QuotaExceededException(violations);
    }
  }

  /**
   * Checks that another disk fits within the grant's storage limits. Locks the grant row like
   * {@link #checkVmFits}, so the caller must record the disk in the same transaction.
   *
   * @param storageClass the class the disk will use, or null
   * @throws QuotaExceededException if a storage limit would be exceeded
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void checkDiskFits(UUID grantId, long sizeMb, String storageClass) {
    check(
        grantId,
        lockGrant(grantId),
        new Usage(
            0,
            0,
            0,
            sizeMb,
            storageClass == null ? Map.of() : Map.of(storageClass, sizeMb),
            Map.of()));
  }

  /**
   * Checks that another device of this type fits within the grant's limits. Locks the grant row
   * like {@link #checkVmFits}, so the caller must record the device in the same transaction.
   *
   * @throws QuotaExceededException if the limit for the type would be exceeded
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void checkDeviceFits(UUID grantId, String type) {
    check(grantId, lockGrant(grantId), new Usage(0, 0, 0, 0, Map.of(), Map.of(type, 1)));
  }

  /** Holds the grant's limits until the caller's transaction ends, so that changes take turns. */
  @Transactional(propagation = Propagation.MANDATORY)
  public TenantDatacenterGrantEntity lockGrant(UUID grantId) {
    TenantDatacenterGrantEntity grant =
        entityManager.find(TenantDatacenterGrantEntity.class, grantId);
    if (grant == null) {
      throw new EntityNotFoundException("Tenant datacenter grant not found");
    }
    // Refresh rather than a locking query: the grant may already be loaded in this persistence
    // context, and a query would hand back that copy with limits read before the lock was held.
    entityManager.refresh(grant, LockModeType.PESSIMISTIC_WRITE);
    return grant;
  }

  /**
   * Checks that changing one of the grant's VMs from {@code current} to {@code next} stays within
   * the limits. Only what grows is checked, so a VM can always be made smaller.
   *
   * @throws QuotaExceededException if any limit would be exceeded
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void checkChangeFits(UUID grantId, VmSpec current, VmSpec next) {
    TenantDatacenterGrantEntity grant = lockGrant(grantId);
    Usage before = sum(List.of(current));
    Usage after = sum(List.of(next));
    Map<String, Long> byClass = new HashMap<>();
    after
        .storageMbByClass()
        .forEach(
            (storageClass, mb) ->
                byClass.put(
                    storageClass, mb - before.storageMbByClass().getOrDefault(storageClass, 0L)));
    check(
        grantId,
        grant,
        new Usage(
            after.vms() - before.vms(),
            after.cpus() - before.cpus(),
            after.memoryMb() - before.memoryMb(),
            after.storageMb() - before.storageMb(),
            byClass,
            // A resize does not change the devices of a VM.
            Map.of()));
    checkGuarantees(grant, List.of(current), List.of(next));
  }

  /** Resources currently counted against a grant. */
  @Transactional(readOnly = true)
  public Usage getUsage(UUID grantId) {
    return sum(countedSpecs(grantId));
  }

  private List<VmSpec> countedSpecs(UUID grantId) {
    return vmRepository.findSpecsCountedAgainstGrant(grantId).stream()
        .map(json -> objectMapper.readValue(json, VmSpec.class))
        .toList();
  }

  private static Usage sum(Iterable<VmSpec> specs) {
    long vms = 0;
    long cpus = 0;
    long memoryMb = 0;
    long storageMb = 0;
    Map<String, Long> byClass = new HashMap<>();
    Map<String, Integer> devices = new HashMap<>();
    for (VmSpec spec : specs) {
      vms++;
      VmPlacement.devices(spec).forEach((type, count) -> devices.merge(type, count, Integer::sum));
      if (spec.getCompute() != null) {
        cpus += orZero(spec.getCompute().getCpus());
        memoryMb += orZero(spec.getCompute().getMemorySizeMb());
      }
      if (spec.getStorage() == null || spec.getStorage().getDisks() == null) {
        continue;
      }
      for (DiskSpec disk : spec.getStorage().getDisks()) {
        long sizeMb = orZero(disk.getSizeMb());
        storageMb += sizeMb;
        String storageClass =
            disk.getStorageClass() != null && !disk.getStorageClass().isBlank()
                ? disk.getStorageClass()
                : spec.getStorage().getVmStorageClass();
        if (storageClass != null && !storageClass.isBlank()) {
          byClass.merge(storageClass, sizeMb, Long::sum);
        }
      }
    }
    return new Usage(vms, cpus, memoryMb, storageMb, byClass, devices);
  }

  private static long orZero(Integer value) {
    return value != null ? value : 0L;
  }

  private static void checkCount(
      Map<String, String> violations,
      String limitName,
      String label,
      Integer limit,
      long used,
      long requested) {
    if (limit != null && requested > 0 && used + requested > limit) {
      violations.put(
          limitName,
          String.format("%s: %d requested, %d of %d in use", label, requested, used, limit));
    }
  }

  private static void checkSize(
      Map<String, String> violations,
      String limitName,
      String label,
      Integer limitGb,
      long usedMb,
      long requestedMb) {
    if (limitGb != null && requestedMb > 0 && usedMb + requestedMb > limitGb * MB_PER_GB) {
      violations.put(
          limitName,
          String.format(
              "%s: %s GB requested, %s of %d GB in use",
              label, formatGb(requestedMb), formatGb(usedMb), limitGb));
    }
  }

  private static String formatGb(long mb) {
    return mb % MB_PER_GB == 0
        ? String.valueOf(mb / MB_PER_GB)
        : String.format(Locale.ROOT, "%.2f", (double) mb / MB_PER_GB);
  }
}
