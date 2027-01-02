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

import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NetworkSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.OsSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.BackUpVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DeleteVMBackupRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.RestoreVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.providers.backup.BackupContents;
import com.yorel.muxon.services.actions.VmActions;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import com.yorel.muxon.services.backup.VmBackups;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.leases.LeaseTarget;
import com.yorel.muxon.services.placement.VmPlacement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Starts backups and restores of VMs, with the checks that every change of a VM has. Core offers no
 * API for them: the edition that does decides which backup belongs to which VM.
 */
@Service
public class VmBackupService {

  private final VmRepository vmRepository;
  private final TenantDatacenterGrantRepository grantRepository;
  private final TenantQuotaService quotaService;
  private final VmsService vmsService;
  private final VmDayTwoService dayTwo;
  private final LeaseService leaseService;
  private final VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow;
  private final ObjectMapper objectMapper;
  private final TransactionTemplate transaction;

  public VmBackupService(
      VmRepository vmRepository,
      TenantDatacenterGrantRepository grantRepository,
      TenantQuotaService quotaService,
      VmsService vmsService,
      VmDayTwoService dayTwo,
      LeaseService leaseService,
      VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub workflow,
      ObjectMapper objectMapper,
      PlatformTransactionManager transactionManager) {
    this.vmRepository = vmRepository;
    this.grantRepository = grantRepository;
    this.quotaService = quotaService;
    this.vmsService = vmsService;
    this.dayTwo = dayTwo;
    this.leaseService = leaseService;
    this.workflow = workflow;
    this.objectMapper = objectMapper;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  private Approvals approvals = Approvals.NONE;

  @Autowired
  void setApprovals(Approvals approvals) {
    this.approvals = approvals;
  }

  private VmActions actions = VmActions.NONE;

  @Autowired
  void setActions(VmActions actions) {
    this.actions = actions;
  }

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  private VmBackups backups = VmBackups.NONE;

  @Autowired
  void setBackups(VmBackups backups) {
    this.backups = backups;
  }

  /**
   * A backup to make.
   *
   * @param id names it in the {@code VmBackupEvent} that reports the outcome
   * @param isProtected whether scheduled jobs must not remove it
   */
  public record NewBackup(UUID id, String storage, boolean isProtected) {}

  /**
   * A backup to restore.
   *
   * @param backupId the edition's ID of it, which a request that waits for approval names
   * @param contents what is in it
   */
  public record Source(UUID backupId, UUID providerId, String volume, BackupContents contents) {}

  /**
   * @param request what the user sent, for a rule that holds it
   */
  public record NewVm(
      UUID grantId,
      String name,
      UUID stackId,
      String storageClass,
      List<NicSpec> nics,
      Instant expiresAt,
      UUID backupPolicyId,
      boolean start,
      Object request,
      String approvalNote) {}

  public record Started(UUID vmId, UUID jobId) {}

  /**
   * Backs up a VM now.
   *
   * @param record runs in the transaction in which the VM was found idle
   * @param undo runs when the job could not be created
   */
  public UUID backUp(
      UUID tenantId, UUID vmId, UUID providerId, NewBackup backup, Runnable record, Runnable undo) {
    VmEntity vm = dayTwo.requireVm(tenantId, vmId);
    transaction.executeWithoutResult(
        status -> {
          quotaService.lockGrant(vm.getTenantDatacenterGrantId());
          dayTwo.refresh(vm);
          VmDayTwoService.requireStatus(vm, "backed up", VmStatus.ACTIVE, VmStatus.STOPPED);
          dayTwo.requireIdle(vm);
          record.run();
        });
    return dispatch(
        () ->
            workflow.backUpVM(
                BackUpVMRequest.newBuilder()
                    .setVmId(vm.getId().toString())
                    .setProviderId(providerId.toString())
                    .setBackupId(backup.id().toString())
                    .setStorage(backup.storage())
                    .setProtected(backup.isProtected())
                    .build()),
        undo);
  }

  /** Deletes a backup from its storage. The VM may be deleted already. */
  public UUID deleteBackup(UUID vmId, UUID providerId, UUID backupId, String volume) {
    return dispatch(
        () ->
            workflow.deleteVMBackup(
                DeleteVMBackupRequest.newBuilder()
                    .setVmId(vmId.toString())
                    .setProviderId(providerId.toString())
                    .setBackupId(backupId.toString())
                    .setVolume(volume)
                    .build()),
        () -> {});
  }

  /** Restores a backup as another VM, which counts like any new VM. */
  public Started restoreAsNew(UUID tenantId, Source source, NewVm wanted) {
    TenantDatacenterGrantEntity grant =
        grantRepository
            .findByIdAndTenant_Id(wanted.grantId(), tenantId)
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
    vmsService.validatePlacement(tenantId, grant.getId(), wanted.stackId(), wanted.nics());
    VmSpec spec = specOf(source.contents(), wanted.storageClass(), wanted.nics());
    vmsService.fillInStorageClass(grant, spec);
    vmsService.requireAllowedStorageClasses(tenantId, grant, spec);
    Instant expiresAt = leaseService.expiryOfNewVm(tenantId, wanted.stackId(), wanted.expiresAt());

    VmEntity vm = new VmEntity();
    vm.setTenantDatacenterGrantId(grant.getId());
    vm.setName(wanted.name());
    vm.setSpec(objectMapper.writeValueAsString(spec));
    vm.setStatus(VmStatus.PENDING);
    vm.setPowerState(VmPowerState.UNKNOWN);
    vm.setStackId(wanted.stackId());
    vm.setSubnetId(VmDevices.firstSubnet(spec));
    vm.setCreatedAt(Instant.now());
    vm.setUpdatedAt(Instant.now());
    transaction.executeWithoutResult(
        status -> {
          quotaService.checkVmFits(grant.getId(), spec);
          vmsService.requireFreeNames(grant.getId(), List.of(wanted.name()));
          approvals.admit(
              new GovernedChange(
                  // Its request says that the new VM comes from a backup.
                  GovernedChange.Kind.VM_CREATE,
                  tenantId,
                  grant.getId(),
                  source.backupId(),
                  wanted.name(),
                  List.of(new GovernedChange.VmChange(wanted.name(), null, spec, null)),
                  null,
                  wanted.request(),
                  wanted.approvalNote()));
          vmRepository.save(vm);
          leaseService.created(LeaseTarget.vm(vm.getId(), tenantId), expiresAt);
          // The edition can point to the row in the same transaction.
          vmRepository.flush();
          backups.created(tenantId, vm.getId(), wanted.backupPolicyId());
          // The operating system is what the backup says, so there is nobody to ask.
          placement.check(grant.getId(), List.of(vm.getId()), false);
        });
    UUID jobId =
        dispatch(
            () ->
                workflow.restoreVM(
                    RestoreVMRequest.newBuilder()
                        .setVmId(vm.getId().toString())
                        .setProviderId(source.providerId().toString())
                        .setVolume(source.volume())
                        .setStart(wanted.start())
                        .build()),
            () -> vmRepository.markCreateDispatchFailed(vm.getId()));
    return new Started(vm.getId(), jobId);
  }

  /**
   * Replaces a stopped VM with one of its backups. The VM keeps its name and network cards.
   *
   * @param safety the backup of the current state to make first, or null for none
   * @param record runs in the transaction in which the VM was found idle
   * @param undo runs when the job could not be created
   */
  public UUID restoreOver(
      UUID tenantId,
      UUID vmId,
      Source source,
      NewBackup safety,
      Consumer<VmEntity> record,
      Runnable undo) {
    VmEntity vm = dayTwo.requireVm(tenantId, vmId);
    actions.check(vm, VmAction.SNAPSHOTS);
    RestoreVMRequest.Builder grpc =
        RestoreVMRequest.newBuilder()
            .setVmId(vm.getId().toString())
            .setProviderId(source.providerId().toString())
            .setVolume(source.volume())
            .setReplace(true);
    if (safety != null) {
      grpc.setBackupId(safety.id().toString())
          .setStorage(safety.storage())
          .setProtected(safety.isProtected());
    }
    transaction.executeWithoutResult(
        status -> {
          quotaService.lockGrant(vm.getTenantDatacenterGrantId());
          dayTwo.refresh(vm);
          VmDayTwoService.requireStatus(vm, "restored", VmStatus.STOPPED, VmStatus.ERROR);
          if (vm.getExternalId() == null || vm.getExternalId().isBlank()) {
            throw new IllegalStateException(
                "This VM was never created on the hypervisor. Restore the backup as a new VM.");
          }
          dayTwo.requireIdle(vm);
          ObjectNode current = dayTwo.spec(vm.getSpec());
          VmDayTwoService.requireNoDeviceChange(current);
          placement.requireNoDeviceChange(vm.getId());
          ObjectNode next = replaced(current, source.contents());
          quotaService.checkChangeFits(
              vm.getTenantDatacenterGrantId(), dayTwo.read(current), dayTwo.read(next));
          placement.checkSize(vm, current.toString(), next.toString());
          dayTwo.reserve(vm, VmSpecs.largest(current, next));
          grpc.setSpecJson(objectMapper.writeValueAsString(next));
          record.accept(vm);
        });
    return dispatch(
        () -> workflow.restoreVM(grpc.build()),
        () -> {
          dayTwo.release(vm.getId());
          undo.run();
        });
  }

  /** What a restored VM is. This is also what a cost estimate is made from. */
  public static VmSpec specOf(BackupContents contents, String storageClass, List<NicSpec> nics) {
    VmSpec spec =
        new VmSpec()
            .compute(new ComputeSpec().cpus(contents.cpus()).memorySizeMb(contents.memoryMb()))
            .storage(
                new StorageSpec()
                    .disks(disksOf(contents))
                    .vmStorageClass(
                        storageClass == null || storageClass.isBlank() ? null : storageClass))
            .network(new NetworkSpec().nics(nics == null ? new ArrayList<>() : nics));
    if (contents.osType() != null) {
      spec.setOs(new OsSpec().type(OsSpec.TypeEnum.fromValue(contents.osType())));
    }
    return spec;
  }

  private static List<DiskSpec> disksOf(BackupContents contents) {
    return contents.disks().stream()
        .map(
            disk ->
                new DiskSpec()
                    .sizeMb(disk.sizeMb())
                    .slot(disk.slot())
                    .fixed(disk.fixed() ? true : null))
        .toList();
  }

  /** The current spec with the CPUs, memory and disks of the backup. */
  private ObjectNode replaced(ObjectNode current, BackupContents contents) {
    ObjectNode next = current.deepCopy();
    ObjectNode restored = objectMapper.valueToTree(specOf(contents, null, List.of()));
    next.withObjectProperty("compute")
        .put("cpus", contents.cpus())
        .put("memorySizeMb", contents.memoryMb());
    var disks = VmSpecs.disks(restored);
    for (int i = 0; i < disks.size(); i++) {
      ObjectNode before = VmSpecs.disk(current, VmSpecs.slotOf(disks.get(i), i));
      if (before != null && before.hasNonNull("storageClass")) {
        ((ObjectNode) disks.get(i)).set("storageClass", before.get("storageClass"));
      }
    }
    next.withObjectProperty("storage").set("disks", disks);
    return next;
  }

  private UUID dispatch(java.util.function.Supplier<JobResponse> call, Runnable undo) {
    try {
      return UUID.fromString(call.get().getJobId());
    } catch (RuntimeException e) {
      transaction.executeWithoutResult(status -> undo.run());
      throw e;
    }
  }
}
