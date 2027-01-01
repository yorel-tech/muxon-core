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

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmDiskResize;
import com.yorel.muxon.api.model.VmOperationResponse;
import com.yorel.muxon.api.model.VmResizeRequest;
import com.yorel.muxon.api.model.VmSnapshot;
import com.yorel.muxon.api.model.VmSnapshotCreateRequest;
import com.yorel.muxon.api.model.VmSnapshotListResponse;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.model.VmSnapshotStatus;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.ResizeVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMSnapshotRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActions;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.placement.VmPlacement;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Changes to VMs that exist: resize and snapshots. */
@Service
public class VmDayTwoService {

  static final int MAX_SNAPSHOTS = 32;

  private static final Set<JobStatus> IN_PROGRESS = Set.of(JobStatus.PENDING, JobStatus.RUNNING);

  /** How long a reservation holds without a job, which covers the time it takes to create one. */
  private static final Duration RESERVATION_GRACE = Duration.ofMinutes(1);

  private final VmRepository vmRepository;
  private final VmSnapshotRepository snapshotRepository;
  private final JobRepository jobRepository;
  private final TenantQuotaService quotaService;
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate transaction;

  @PersistenceContext private EntityManager entityManager;

  public VmDayTwoService(
      VmRepository vmRepository,
      VmSnapshotRepository snapshotRepository,
      JobRepository jobRepository,
      TenantQuotaService quotaService,
      VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow,
      ObjectMapper objectMapper,
      PlatformTransactionManager transactionManager) {
    this.vmRepository = vmRepository;
    this.snapshotRepository = snapshotRepository;
    this.jobRepository = jobRepository;
    this.quotaService = quotaService;
    this.workflow = workflow;
    this.objectMapper = objectMapper;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  private Approvals approvals = Approvals.NONE;

  @Autowired
  void setApprovals(Approvals approvals) {
    this.approvals = approvals;
  }

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  private VmActions actions = VmActions.NONE;

  @Autowired
  void setActions(VmActions actions) {
    this.actions = actions;
  }

  // ── Resize ────────────────────────────────────────────────────────────────

  public VmOperationResponse resize(UUID tenantId, UUID vmId, VmResizeRequest request) {
    VmEntity vm = requireVm(tenantId, vmId);
    actions.check(vm, VmAction.RESIZE);
    ResizeVMRequest.Builder grpc =
        ResizeVMRequest.newBuilder()
            .setVmId(vm.getId().toString())
            .setExternalId(externalId(vm))
            .setGrantId(vm.getTenantDatacenterGrantId().toString());

    transaction.executeWithoutResult(
        status -> {
          quotaService.lockGrant(vm.getTenantDatacenterGrantId());
          refresh(vm);
          requireStatus(vm, "resized", VmStatus.ACTIVE, VmStatus.STOPPED);
          requireIdle(vm);
          ObjectNode current = spec(vm.getSpec());
          requireNoDeviceChange(current);
          placement.requireNoDeviceChange(vm.getId());

          Integer cpus = changed(request.getCpus(), current, "cpus");
          Integer memoryMb = changed(request.getMemorySizeMb(), current, "memorySizeMb");
          if ((cpus != null || memoryMb != null) && vm.getStatus() != VmStatus.STOPPED) {
            throw new IllegalStateException("Stop the VM before you change its CPUs or memory");
          }
          Map<Integer, Long> disks = grownDisks(request.getDisks(), current);
          if (cpus == null && memoryMb == null && disks.isEmpty()) {
            throw new IllegalArgumentException("The VM already has this size");
          }

          ObjectNode next = current.deepCopy();
          VmSpecs.applyResize(next, cpus, memoryMb, disks);
          quotaService.checkChangeFits(vm.getTenantDatacenterGrantId(), read(current), read(next));
          placement.checkSize(vm, current.toString(), next.toString());
          approvals.admit(
              new GovernedChange(
                  GovernedChange.Kind.VM_RESIZE,
                  tenantId,
                  vm.getTenantDatacenterGrantId(),
                  vm.getId(),
                  vm.getName(),
                  List.of(
                      new GovernedChange.VmChange(vm.getName(), read(current), read(next), null)),
                  null,
                  request,
                  request.getApprovalNote()));
          reserve(vm, VmSpecs.largest(current, next));

          if (cpus != null) {
            grpc.setCpus(cpus);
          }
          if (memoryMb != null) {
            grpc.setMemoryMb(memoryMb);
          }
          grpc.clearDiskSizesMb().putAllDiskSizesMb(disks);
        });

    return dispatch(
        () -> workflow.resizeVM(grpc.build()),
        () -> release(vm.getId()),
        "VM resize initiated — job: ");
  }

  private static Integer changed(Integer requested, ObjectNode spec, String field) {
    return requested == null || requested == spec.path("compute").path(field).asInt(0)
        ? null
        : requested;
  }

  private static Map<Integer, Long> grownDisks(List<VmDiskResize> requested, ObjectNode spec) {
    Map<Integer, Long> grown = new LinkedHashMap<>();
    for (VmDiskResize change : requested == null ? List.<VmDiskResize>of() : requested) {
      ObjectNode disk = VmSpecs.disk(spec, change.getSlot());
      if (disk == null) {
        throw new IllegalArgumentException("The VM has no disk in slot " + change.getSlot());
      }
      long size = disk.path("sizeMb").asLong(0);
      if (change.getSizeMb() < size) {
        throw new IllegalArgumentException("Disks cannot be made smaller");
      }
      if (change.getSizeMb() > size) {
        if (disk.path("fixed").asBoolean(false)) {
          throw new IllegalStateException(VmDevices.FIXED_DISK);
        }
        grown.put(change.getSlot(), change.getSizeMb().longValue());
      }
    }
    return grown;
  }

  // ── Guarantee ─────────────────────────────────────────────────────────────

  /**
   * Sets what the VM always gets. The hypervisor is told within a minute, without a job. Only the
   * Enterprise edition has an endpoint for this.
   *
   * @param cpus null for the share of the tenant
   * @param memoryMb null for the share of the tenant
   */
  public VmSpec changeGuarantee(UUID tenantId, UUID vmId, Double cpus, Long memoryMb) {
    VmEntity vm = requireVm(tenantId, vmId);
    actions.check(vm, VmAction.RESIZE);
    return transaction.execute(
        status -> {
          quotaService.lockGrant(vm.getTenantDatacenterGrantId());
          refresh(vm);
          requireStatus(
              vm, "given another guarantee", VmStatus.ACTIVE, VmStatus.STOPPED, VmStatus.SUSPENDED);
          requireIdle(vm);
          ObjectNode current = spec(vm.getSpec());
          ObjectNode next = current.deepCopy();
          ObjectNode compute = next.withObjectProperty("compute");
          if (cpus == null) {
            compute.remove(Guarantee.CPUS);
          } else {
            compute.put(Guarantee.CPUS, cpus);
          }
          if (memoryMb == null) {
            compute.remove(Guarantee.MEMORY_MB);
          } else {
            compute.put(Guarantee.MEMORY_MB, memoryMb);
          }
          VmSpec wanted = read(next);
          VmPlacement.requireWithinSize(wanted.getCompute());
          quotaService.checkChangeFits(vm.getTenantDatacenterGrantId(), read(current), wanted);
          placement.checkSize(vm, current.toString(), next.toString());
          vm.setSpec(objectMapper.writeValueAsString(next));
          vm.setUpdatedAt(Instant.now());
          vmRepository.save(vm);
          return wanted;
        });
  }

  // ── Snapshots ─────────────────────────────────────────────────────────────

  public VmSnapshotListResponse listSnapshots(UUID tenantId, UUID vmId) {
    requireVm(tenantId, vmId);
    List<VmSnapshot> items = new ArrayList<>();
    for (VmSnapshotEntity snapshot : snapshotRepository.findByVmIdOrderByCreatedAtDesc(vmId)) {
      ObjectNode spec = spec(snapshot.getVmSpec());
      items.add(
          new VmSnapshot()
              .id(snapshot.getId())
              .name(snapshot.getName())
              .description(snapshot.getDescription())
              .includeMemory(snapshot.isIncludeMemory())
              .status(VmSnapshot.StatusEnum.fromValue(snapshot.getStatus().name()))
              .cpus(spec.path("compute").path("cpus").asInt(0))
              .memorySizeMb(spec.path("compute").path("memorySizeMb").asInt(0))
              .createdAt(snapshot.getCreatedAt().atOffset(ZoneOffset.UTC)));
    }
    return new VmSnapshotListResponse().items(items);
  }

  public VmOperationResponse createSnapshot(
      UUID tenantId, UUID vmId, VmSnapshotCreateRequest request) {
    VmEntity vm = requireVm(tenantId, vmId);
    actions.check(vm, VmAction.SNAPSHOTS);
    String name = request.getName().trim();
    if (name.isEmpty()) {
      throw new IllegalArgumentException("Give the snapshot a name");
    }
    boolean memory = Boolean.TRUE.equals(request.getIncludeMemory());

    VmSnapshotEntity snapshot =
        transaction.execute(
            status -> {
              quotaService.lockGrant(vm.getTenantDatacenterGrantId());
              refresh(vm);
              requireStatus(vm, "snapshotted", VmStatus.ACTIVE, VmStatus.STOPPED);
              requireIdle(vm);
              if (memory && vm.getStatus() != VmStatus.ACTIVE) {
                throw new IllegalStateException("Only a running VM has memory to include");
              }
              if (memory && VmSpecs.hasDevices(objectMapper.readTree(vm.getSpec()))) {
                throw new IllegalStateException(
                    "This VM has devices of its server, such as a GPU, so its memory cannot be"
                        + " included in a snapshot");
              }
              // The seed disk is deleted after the first boot, and a revert would ask for it.
              if (vm.getCustomizationSeedPath() != null) {
                throw new IllegalStateException(
                    "Wait until the VM's first-boot setup or install has finished");
              }
              requireNoDeviceChange(spec(vm.getSpec()));
              placement.requireNoDeviceChange(vm.getId());
              if (snapshotRepository.existsByVmIdAndName(vm.getId(), name)) {
                throw new IllegalStateException("The VM already has a snapshot named " + name);
              }
              if (snapshotRepository.countByVmId(vm.getId()) >= MAX_SNAPSHOTS) {
                throw new IllegalStateException(
                    "A VM can have at most " + MAX_SNAPSHOTS + " snapshots. Delete one first.");
              }
              VmSnapshotEntity created = new VmSnapshotEntity();
              created.setVmId(vm.getId());
              created.setName(name);
              created.setDescription(request.getDescription());
              created.setIncludeMemory(memory);
              created.setStatus(VmSnapshotStatus.CREATING);
              created.setVmSpec(vm.getSpec());
              created.setAttachedIsoItemIds(
                  vm.getAttachedIsoItemIds() == null
                      ? null
                      : new ArrayList<>(vm.getAttachedIsoItemIds()));
              created.setInstall(vm.getInstall());
              return snapshotRepository.save(created);
            });

    return dispatch(
        () -> workflow.createVMSnapshot(snapshotRequest(vm, snapshot)),
        () -> snapshotRepository.deleteById(snapshot.getId()),
        "Snapshot initiated — job: ");
  }

  public VmOperationResponse deleteSnapshot(UUID tenantId, UUID vmId, UUID snapshotId) {
    VmEntity vm = requireVm(tenantId, vmId);
    actions.check(vm, VmAction.SNAPSHOTS);
    VmSnapshotStatus[] before = new VmSnapshotStatus[1];
    VmSnapshotEntity snapshot =
        transaction.execute(
            status -> {
              quotaService.lockGrant(vm.getTenantDatacenterGrantId());
              refresh(vm);
              requireIdle(vm);
              VmSnapshotEntity found = requireSnapshot(vm.getId(), snapshotId);
              before[0] = found.getStatus();
              found.setStatus(VmSnapshotStatus.DELETING);
              return snapshotRepository.save(found);
            });

    return dispatch(
        () -> workflow.deleteVMSnapshot(snapshotRequest(vm, snapshot)),
        () -> restoreStatus(snapshot.getId(), before[0]),
        "Snapshot deletion initiated — job: ");
  }

  public VmOperationResponse revertSnapshot(UUID tenantId, UUID vmId, UUID snapshotId) {
    VmEntity vm = requireVm(tenantId, vmId);
    actions.check(vm, VmAction.SNAPSHOTS);
    VmSnapshotEntity snapshot =
        transaction.execute(
            status -> {
              quotaService.lockGrant(vm.getTenantDatacenterGrantId());
              refresh(vm);
              requireStatus(vm, "reverted", VmStatus.ACTIVE, VmStatus.STOPPED, VmStatus.ERROR);
              requireIdle(vm);
              VmSnapshotEntity found = requireSnapshot(vm.getId(), snapshotId);
              if (found.getStatus() != VmSnapshotStatus.AVAILABLE) {
                throw new IllegalStateException("The snapshot is not available");
              }
              ObjectNode current = spec(vm.getSpec());
              requireNoDeviceChange(current);
              placement.requireNoDeviceChange(vm.getId());
              if (found.isIncludeMemory() && VmSpecs.hasDevices(current)) {
                throw new IllegalStateException(
                    "This snapshot includes the memory of the VM from a time without devices."
                        + " Remove the devices of the VM first.");
              }
              ObjectNode next = spec(found.getVmSpec());
              VmSpecs.copyDevices(current, next);
              // A revert gives the VM the size it had, which the grant may no longer have room for.
              quotaService.checkChangeFits(
                  vm.getTenantDatacenterGrantId(), read(current), read(next));
              placement.checkSize(vm, current.toString(), next.toString());
              reserve(vm, VmSpecs.largest(current, next));
              found.setStatus(VmSnapshotStatus.REVERTING);
              return snapshotRepository.save(found);
            });

    return dispatch(
        () -> workflow.revertVMSnapshot(snapshotRequest(vm, snapshot)),
        () -> {
          release(vm.getId());
          restoreStatus(snapshot.getId(), VmSnapshotStatus.AVAILABLE);
        },
        "Revert initiated — job: ");
  }

  // ── helpers ───────────────────────────────────────────────────────────────

  VmEntity requireVm(UUID tenantId, UUID vmId) {
    return vmRepository
        .findByIdAndTenantId(vmId, tenantId)
        .filter(vm -> vm.getStatus() != VmStatus.DELETED)
        .orElseThrow(() -> new EntityNotFoundException("VM not found"));
  }

  private VmSnapshotEntity requireSnapshot(UUID vmId, UUID snapshotId) {
    return snapshotRepository
        .findByIdAndVmId(snapshotId, vmId)
        .orElseThrow(() -> new EntityNotFoundException("Snapshot not found"));
  }

  /** Reads the VM again, so that checks see what was committed before the lock was held. */
  void refresh(VmEntity vm) {
    if (entityManager != null && entityManager.contains(vm)) {
      entityManager.refresh(vm);
    }
  }

  static void requireStatus(VmEntity vm, String verb, VmStatus... allowed) {
    if (!List.of(allowed).contains(vm.getStatus())) {
      throw new IllegalStateException("A VM with status " + vm.getStatus() + " cannot be " + verb);
    }
  }

  void requireIdle(VmEntity vm) {
    boolean busy =
        !jobRepository
                .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
                    List.of(vm.getId()), IN_PROGRESS)
                .isEmpty()
            || (vm.getReservedSpec() != null
                && vm.getUpdatedAt() != null
                && vm.getUpdatedAt().isAfter(Instant.now().minus(RESERVATION_GRACE)));
    if (busy) {
      throw new IllegalStateException("The VM is busy with another task. Try again when it ends.");
    }
  }

  static void requireNoDeviceChange(ObjectNode spec) {
    if (VmSpecs.hasDeviceChange(spec)) {
      throw new IllegalStateException(
          "Wait until the disks, network cards and devices have been changed");
    }
  }

  void reserve(VmEntity vm, ObjectNode spec) {
    vm.setReservedSpec(objectMapper.writeValueAsString(spec));
    vm.setUpdatedAt(Instant.now());
    vmRepository.save(vm);
  }

  void release(UUID vmId) {
    vmRepository
        .findById(vmId)
        .ifPresent(
            vm -> {
              vm.setReservedSpec(null);
              vmRepository.save(vm);
            });
  }

  private void restoreStatus(UUID snapshotId, VmSnapshotStatus status) {
    snapshotRepository
        .findById(snapshotId)
        .ifPresent(
            snapshot -> {
              snapshot.setStatus(status);
              snapshotRepository.save(snapshot);
            });
  }

  ObjectNode spec(String json) {
    return (ObjectNode) objectMapper.readTree(json == null || json.isBlank() ? "{}" : json);
  }

  VmSpec read(ObjectNode spec) {
    return objectMapper.treeToValue(spec, VmSpec.class);
  }

  private static String externalId(VmEntity vm) {
    return vm.getExternalId() != null ? vm.getExternalId() : "";
  }

  private static VMSnapshotRequest snapshotRequest(VmEntity vm, VmSnapshotEntity snapshot) {
    return VMSnapshotRequest.newBuilder()
        .setVmId(vm.getId().toString())
        .setExternalId(externalId(vm))
        .setGrantId(vm.getTenantDatacenterGrantId().toString())
        .setSnapshotId(snapshot.getId().toString())
        .build();
  }

  /** Creates the job, and undoes what was recorded for it if the orchestrator does not take it. */
  private VmOperationResponse dispatch(Supplier<JobResponse> call, Runnable undo, String message) {
    JobResponse job;
    try {
      job = call.get();
    } catch (RuntimeException e) {
      transaction.executeWithoutResult(status -> undo.run());
      throw e;
    }
    VmOperationResponse response = new VmOperationResponse();
    response.setMessage(message + job.getJobId());
    response.setOperationId(UUID.fromString(job.getJobId()));
    return response;
  }
}
