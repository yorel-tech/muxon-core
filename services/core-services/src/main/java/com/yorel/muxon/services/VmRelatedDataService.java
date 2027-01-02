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
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmBackupSummary;
import com.yorel.muxon.api.model.VmDevice;
import com.yorel.muxon.api.model.VmGuarantee;
import com.yorel.muxon.api.model.VmPlacementGroup;
import com.yorel.muxon.api.model.VmTask;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.GrantShare;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository.GrantDatacenterName;
import com.yorel.muxon.services.actions.VmActions;
import com.yorel.muxon.services.backup.VmBackups;
import com.yorel.muxon.services.leases.Lease;
import com.yorel.muxon.services.leases.LeaseModels;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.placement.VmPlacement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Adds to VMs what other tables know about them: the job in progress, and the names of the
 * datacenter, image and ISOs, the expiry date, and the actions that are closed. One query per
 * table, however many VMs there are.
 */
@Service
public class VmRelatedDataService {

  private static final Set<JobStatus> IN_PROGRESS = Set.of(JobStatus.PENDING, JobStatus.RUNNING);

  private final JobRepository jobRepository;
  private final TenantDatacenterGrantRepository grantRepository;
  private final ContentItemRepository contentItemRepository;
  private final LeaseService leaseService;
  private final VmMoves moves;

  public VmRelatedDataService(
      JobRepository jobRepository,
      TenantDatacenterGrantRepository grantRepository,
      ContentItemRepository contentItemRepository,
      LeaseService leaseService,
      VmMoves moves) {
    this.jobRepository = jobRepository;
    this.grantRepository = grantRepository;
    this.contentItemRepository = contentItemRepository;
    this.leaseService = leaseService;
    this.moves = moves;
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

  public void addTo(List<Vm> vms) {
    if (vms.isEmpty()) {
      return;
    }
    Map<UUID, JobEntity> tasks = findTasks(vms.stream().map(Vm::getId).toList());
    Map<UUID, String> datacenters = findDatacenterNames(vms);
    Map<UUID, String> contentItems = findContentItemNames(vms);
    Map<UUID, Lease> leases = findLeases(vms);
    Map<UUID, Set<VmAction>> closed = actions.closedActions(vms.stream().map(Vm::getId).toList());
    Map<UUID, VmBackupSummary> backedUp = backups.summaries(vms.stream().map(Vm::getId).toList());

    Map<UUID, VmPlacementGroup> groups = placement.groupsOf(vms.stream().map(Vm::getId).toList());
    Map<UUID, List<VmDevice>> devices = placement.devicesOf(vms.stream().map(Vm::getId).toList());

    Map<UUID, VmMove> moving = moves.openOf(vms.stream().map(Vm::getId).toList());
    Map<UUID, GrantShare> shares = findShares(vms);

    for (Vm vm : vms) {
      VmMove move = moving.get(vm.getId());
      vm.setMoveWaiting(move != null && move.state() == VmMove.State.WAITING);
      vm.setPlacementGroup(groups.get(vm.getId()));
      vm.setDevices(devices.getOrDefault(vm.getId(), List.of()));
      vm.setGuarantee(guarantee(shares.get(vm.getTenantDatacenterGrantId()), vm));
      vm.setBackup(backedUp.get(vm.getId()));
      JobEntity task = tasks.get(vm.getId());
      vm.setCurrentTask(task == null ? null : toVmTask(task));
      vm.setDatacenterName(datacenters.get(vm.getTenantDatacenterGrantId()));
      vm.setContentItemName(nameOf(vm.getContentItemId(), contentItems));
      vm.setInstallIsoName(nameOf(vm.getInstallIsoContentItemId(), contentItems));
      vm.setAttachedIsoNames(
          attachedIsoIds(vm).map(contentItems::get).filter(Objects::nonNull).toList());
      vm.setRestrictedActions(
          closed.getOrDefault(vm.getId(), Set.of()).stream()
              .filter(action -> action != VmAction.DELETE || !VmActions.failed(status(vm)))
              .sorted()
              .toList());
      Lease lease = leases.get(vm.getId());
      vm.setLease(lease == null ? null : LeaseModels.toModel(leaseService.view(lease)));
    }
  }

  private static com.yorel.muxon.api.enums.VmStatus status(Vm vm) {
    return com.yorel.muxon.api.enums.VmStatus.valueOf(vm.getStatus().name());
  }

  private Map<UUID, Lease> findLeases(List<Vm> vms) {
    Map<UUID, UUID> stackByVm = new HashMap<>();
    vms.forEach(vm -> stackByVm.put(vm.getId(), vm.getStackId()));
    return leaseService.ofVms(stackByVm);
  }

  /** The oldest job in progress of each VM, which is the one the worker takes first. */
  private Map<UUID, JobEntity> findTasks(Collection<UUID> vmIds) {
    return jobRepository
        .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(vmIds, IN_PROGRESS)
        .stream()
        .collect(
            Collectors.toMap(JobEntity::getTargetEntityId, job -> job, (oldest, job) -> oldest));
  }

  private Map<UUID, String> findDatacenterNames(List<Vm> vms) {
    Set<UUID> grantIds =
        vms.stream().map(Vm::getTenantDatacenterGrantId).collect(Collectors.toSet());
    return grantRepository.findDatacenterNames(grantIds).stream()
        .collect(
            Collectors.toMap(
                GrantDatacenterName::getGrantId, GrantDatacenterName::getDatacenterName));
  }

  private Map<UUID, GrantShare> findShares(List<Vm> vms) {
    Set<UUID> grantIds =
        vms.stream().map(Vm::getTenantDatacenterGrantId).collect(Collectors.toSet());
    return grantRepository.findAllById(grantIds).stream()
        .collect(
            Collectors.toMap(
                TenantDatacenterGrantEntity::getId, grant -> TenantQuotaService.shareOf(grant)));
  }

  private static VmGuarantee guarantee(GrantShare share, Vm vm) {
    ComputeSpec compute = vm.getSpec() == null ? null : vm.getSpec().getCompute();
    if (share == null || compute == null) {
      return null;
    }
    boolean ownCpus = compute.getGuaranteedCpus() != null;
    boolean ownMemory = compute.getGuaranteedMemoryMb() != null;
    if (share.cpuPercent() == 0 && share.memoryPercent() == 0 && !ownCpus && !ownMemory) {
      return null;
    }
    Guarantee guarantee = TenantQuotaService.guaranteeOf(share, vm.getSpec());
    return new VmGuarantee()
        .cpus(guarantee.cpus())
        .memoryMb(guarantee.memoryMb())
        .ownCpus(ownCpus)
        .ownMemory(ownMemory);
  }

  private Map<UUID, String> findContentItemNames(List<Vm> vms) {
    Set<UUID> ids =
        vms.stream()
            .flatMap(
                vm ->
                    Stream.concat(
                        Stream.of(vm.getContentItemId(), vm.getInstallIsoContentItemId())
                            .filter(Objects::nonNull),
                        attachedIsoIds(vm)))
            .collect(Collectors.toSet());
    return ids.isEmpty()
        ? Map.of()
        : contentItemRepository.findAllById(ids).stream()
            .collect(Collectors.toMap(ContentItemEntity::getId, ContentItemEntity::getName));
  }

  private static Stream<UUID> attachedIsoIds(Vm vm) {
    return vm.getAttachedIsoItemIds() == null
        ? Stream.empty()
        : vm.getAttachedIsoItemIds().stream();
  }

  private static String nameOf(UUID id, Map<UUID, String> names) {
    return id == null ? null : names.get(id);
  }

  private static VmTask toVmTask(JobEntity job) {
    return new VmTask()
        .id(job.getId())
        .jobType(job.getJobType().name())
        .status(VmTask.StatusEnum.fromValue(job.getStatus().name()))
        .progressPercentage(job.getProgressPercentage() == null ? 0 : job.getProgressPercentage())
        .currentStep(job.getCurrentStep())
        .createdAt(toOffsetDateTime(job.getCreatedAt()))
        .startedAt(toOffsetDateTime(job.getStartedAt()));
  }

  private static OffsetDateTime toOffsetDateTime(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
