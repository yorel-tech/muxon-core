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
import com.yorel.muxon.api.model.DeviceState;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmDiskAddRequest;
import com.yorel.muxon.api.model.VmNicAddRequest;
import com.yorel.muxon.api.model.VmOperationResponse;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.actions.VmActions;
import com.yorel.muxon.services.approval.Approvals;
import com.yorel.muxon.services.approval.GovernedChange;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Adds and removes disks and network cards of existing VMs.
 *
 * <p>A change is recorded in the VM's spec before its job is created, with the device marked as
 * adding or removing. A new disk then counts toward the grant's limits at once, and a second change
 * to the same VM is refused. The worker's entity event settles the entry.
 */
@Service
public class VmHardwareService {

  private static final SecureRandom RANDOM = new SecureRandom();

  @Autowired private VmRepository vmRepository;
  @Autowired private JobRepository jobRepository;
  @Autowired private TenantDatacenterGrantRepository grantRepository;
  @Autowired private TenantQuotaService tenantQuotaService;
  @Autowired private VmsService vmsService;
  @Autowired private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub vmWorkflowStub;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private PlatformTransactionManager transactionManager;

  @PersistenceContext private EntityManager entityManager;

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

  public VmOperationResponse addDisk(UUID tenantId, UUID vmId, VmDiskAddRequest request) {
    return change(
        tenantId,
        vmId,
        VmDevices.DISK,
        "add",
        null,
        (vm, spec) -> {
          TenantDatacenterGrantEntity grant = requireGrant(tenantId, vm);
          DiskSpec disk = new DiskSpec();
          disk.setSizeMb(request.getSizeMb());
          disk.setStorageClass(request.getStorageClass());
          String defaultClass = spec.getStorage().getVmStorageClass();
          vmsService.requireAllowedStorageClasses(
              tenantId,
              grant,
              new VmSpec()
                  .storage(new StorageSpec().vmStorageClass(defaultClass).disks(List.of(disk))));
          String storageClass =
              disk.getStorageClass() == null || disk.getStorageClass().isBlank()
                  ? defaultClass
                  : disk.getStorageClass();
          tenantQuotaService.checkDiskFits(grant.getId(), disk.getSizeMb(), storageClass);
          // Slot 0 is the boot disk, which a VM has even when its spec lists no disks.
          disk.setSlot(
              VmDevices.freeSlot(
                  VmDevices.disks(spec).stream().map(DiskSpec::getSlot).toList(),
                  1,
                  com.yorel.muxon.providers.VmDiskSize.MAX_DISKS));
          VmSpec before = copy(spec);
          VmDevices.disks(spec).add(disk);
          approvals.admit(
              new GovernedChange(
                  GovernedChange.Kind.VM_DISK_ADD,
                  tenantId,
                  grant.getId(),
                  vm.getId(),
                  vm.getName(),
                  List.of(new GovernedChange.VmChange(vm.getName(), before, copy(spec), null)),
                  null,
                  request,
                  request.getApprovalNote()));
          disk.setState(DeviceState.ADDING);
          return disk.getSlot();
        });
  }

  public VmOperationResponse removeDisk(UUID tenantId, UUID vmId, int slot) {
    if (slot == 0) {
      throw new IllegalArgumentException("The boot disk cannot be removed");
    }
    return change(
        tenantId,
        vmId,
        VmDevices.DISK,
        "remove",
        slot,
        (vm, spec) -> {
          DiskSpec disk =
              VmDevices.disks(spec).stream()
                  .filter(d -> d.getSlot() == slot)
                  .findFirst()
                  .orElseThrow(() -> new EntityNotFoundException("The VM has no disk " + slot));
          if (Boolean.TRUE.equals(disk.getFixed())) {
            throw new IllegalStateException(VmDevices.FIXED_DISK);
          }
          disk.setState(DeviceState.REMOVING);
          return slot;
        });
  }

  public VmOperationResponse addNic(UUID tenantId, UUID vmId, VmNicAddRequest request) {
    return change(
        tenantId,
        vmId,
        VmDevices.NIC,
        "add",
        null,
        (vm, spec) -> {
          NicSpec nic = new NicSpec();
          nic.setSubnetId(request.getSubnetId());
          nic.setSecurityGroupIds(request.getSecurityGroupIds());
          vmsService.validatePlacement(
              tenantId, vm.getTenantDatacenterGrantId(), vm.getStackId(), List.of(nic));
          recordImplicitNic(vm, spec);
          nic.setIsPrimary(false);
          nic.setSlot(
              VmDevices.freeSlot(
                  VmDevices.nics(spec).stream().map(NicSpec::getSlot).toList(),
                  0,
                  VmDevices.MAX_NICS));
          nic.setMacAddress(newMacAddress());
          nic.setState(DeviceState.ADDING);
          VmDevices.nics(spec).add(nic);
          return nic.getSlot();
        });
  }

  public VmOperationResponse removeNic(UUID tenantId, UUID vmId, int slot) {
    return change(
        tenantId,
        vmId,
        VmDevices.NIC,
        "remove",
        slot,
        (vm, spec) -> {
          recordImplicitNic(vm, spec);
          NicSpec nic =
              VmDevices.nics(spec).stream()
                  .filter(n -> n.getSlot() == slot)
                  .findFirst()
                  .orElseThrow(
                      () -> new EntityNotFoundException("The VM has no network card " + slot));
          // An empty list means a VM with the one network card every VM is created with.
          if (VmDevices.nics(spec).size() == 1) {
            throw new IllegalArgumentException("A VM keeps at least one network card");
          }
          nic.setState(DeviceState.REMOVING);
          return slot;
        });
  }

  /** A VM created without listing network cards still has one, in slot 0. */
  private static void recordImplicitNic(VmEntity vm, VmSpec spec) {
    if (VmDevices.nics(spec).isEmpty()) {
      VmDevices.nics(spec).add(new NicSpec().isPrimary(true).subnetId(vm.getSubnetId()).slot(0));
    }
  }

  private VmOperationResponse change(
      UUID tenantId,
      UUID vmId,
      String kind,
      String action,
      Integer removedSlot,
      BiFunction<VmEntity, VmSpec, Integer> edit) {
    TransactionTemplate tx = new TransactionTemplate(transactionManager);
    Recorded recorded =
        tx.execute(
            status -> {
              VmEntity vm =
                  vmRepository
                      .findByIdAndTenantId(vmId, tenantId)
                      .orElseThrow(() -> new EntityNotFoundException("VM not found"));
              actions.check(
                  vm, VmDevices.DISK.equals(kind) ? VmAction.DISKS : VmAction.NETWORK_CARDS);
              // Two changes at once would pick the same slot.
              entityManager.refresh(vm, LockModeType.PESSIMISTIC_WRITE);
              requireChangeable(vm);
              VmSpec spec = objectMapper.readValue(vm.getSpec(), VmSpec.class);
              VmDevices.stampSlots(spec);
              // A device whose change never reported back can still be removed.
              if (VmDevices.changeInProgress(
                  spec, removedSlot == null ? null : kind, removedSlot)) {
                throw new IllegalStateException("Another hardware change of this VM is not done");
              }
              int slot = edit.apply(vm, spec);
              save(vm, spec);
              return new Recorded(slot, vm.getTenantDatacenterGrantId());
            });
    JobResponse job;
    try {
      job =
          vmWorkflowStub.changeDevice(
              ChangeVMDeviceRequest.newBuilder()
                  .setVmId(vmId.toString())
                  .setGrantId(recorded.grantId().toString())
                  .setDeviceKind(kind)
                  .setAction(action)
                  .setSlot(recorded.slot())
                  .build());
    } catch (RuntimeException e) {
      // No job will settle the entry, so put it back.
      tx.executeWithoutResult(
          status ->
              vmRepository
                  .findById(vmId)
                  .ifPresent(
                      vm -> {
                        VmSpec spec = objectMapper.readValue(vm.getSpec(), VmSpec.class);
                        VmDevices.finish(spec, kind, recorded.slot(), "remove".equals(action));
                        save(vm, spec);
                      }));
      throw e;
    }
    VmOperationResponse response = new VmOperationResponse();
    response.setOperationId(UUID.fromString(job.getJobId()));
    response.setMessage(
        "VM " + (VmDevices.DISK.equals(kind) ? "disk " : "network card ") + action + " initiated");
    return response;
  }

  private record Recorded(int slot, UUID grantId) {}

  private void requireChangeable(VmEntity vm) {
    if (vm.getStatus() != VmStatus.ACTIVE && vm.getStatus() != VmStatus.STOPPED) {
      throw new IllegalStateException("The VM must be running or stopped to change its hardware");
    }
    if (!jobRepository
        .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
            List.of(vm.getId()), Set.of(JobStatus.PENDING, JobStatus.RUNNING))
        .isEmpty()) {
      throw new IllegalStateException("Wait for the VM's current task to finish");
    }
  }

  private VmSpec copy(VmSpec spec) {
    return objectMapper.readValue(objectMapper.writeValueAsString(spec), VmSpec.class);
  }

  private void save(VmEntity vm, VmSpec spec) {
    vm.setSpec(objectMapper.writeValueAsString(spec));
    vm.setUpdatedAt(Instant.now());
    vmRepository.save(vm);
  }

  private TenantDatacenterGrantEntity requireGrant(UUID tenantId, VmEntity vm) {
    return grantRepository
        .findByIdAndTenant_Id(vm.getTenantDatacenterGrantId(), tenantId)
        .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
  }

  /** A random, locally administered unicast address, by which the card is found again. */
  private static String newMacAddress() {
    byte[] bytes = new byte[5];
    RANDOM.nextBytes(bytes);
    List<String> parts = new ArrayList<>();
    parts.add("02");
    for (byte b : bytes) {
      parts.add(String.format("%02X", b));
    }
    return String.join(":", parts);
  }
}
