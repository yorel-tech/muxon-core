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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.api.model.VmGuarantee;
import com.yorel.muxon.api.model.VmPlacementGroup;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.api.model.VmTask;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository.GrantDatacenterName;
import com.yorel.muxon.services.actions.VmActionPoliciesForTests;
import com.yorel.muxon.services.actions.VmActionPolicy;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.services.placement.VmPlacement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class VmRelatedDataServiceTest {

  private final UUID grantId = UUID.randomUUID();
  private final JobRepository jobs = mock(JobRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final ContentItemRepository contentItems = mock(ContentItemRepository.class);
  private final LeaseService leases = mock(LeaseService.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final VmRelatedDataService service =
      new VmRelatedDataService(jobs, grants, contentItems, leases, moves);

  private final Vm busy = new Vm();
  private final Vm idle = new Vm();

  @BeforeEach
  void setUp() {
    for (Vm vm : List.of(busy, idle)) {
      vm.setId(UUID.randomUUID());
      vm.setTenantDatacenterGrantId(grantId);
    }
    GrantDatacenterName datacenter = mock(GrantDatacenterName.class);
    when(datacenter.getGrantId()).thenReturn(grantId);
    when(datacenter.getDatacenterName()).thenReturn("dogfood");
    when(grants.findDatacenterNames(any())).thenReturn(List.of(datacenter));
  }

  @Test
  void saysWhetherAMoveWaitsForTheVmToStop() {
    Vm waits = new Vm();
    waits.setId(UUID.randomUUID());
    waits.setStatus(VmStatus.ACTIVE);
    VmMove move = mock(VmMove.class);
    when(move.state()).thenReturn(VmMove.State.WAITING);
    when(moves.openOf(List.of(waits.getId()))).thenReturn(Map.of(waits.getId(), move));

    service.addTo(List.of(waits));
    assertEquals(true, waits.getMoveWaiting());

    when(move.state()).thenReturn(VmMove.State.RUNNING);
    service.addTo(List.of(waits));
    assertEquals(false, waits.getMoveWaiting());
  }

  @Test
  void busyVmCarriesItsOldestJob() {
    JobEntity eject = job(JobType.VM_DETACH_ISO, JobStatus.RUNNING);
    JobEntity attach = job(JobType.VM_ATTACH_ISO, JobStatus.PENDING);
    when(jobs.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(eject, attach));

    service.addTo(List.of(busy, idle));

    assertEquals(eject.getId(), busy.getCurrentTask().getId());
    assertEquals("VM_DETACH_ISO", busy.getCurrentTask().getJobType());
    assertEquals(VmTask.StatusEnum.RUNNING, busy.getCurrentTask().getStatus());
    assertNull(idle.getCurrentTask());
  }

  @Test
  void namesTheDatacenterImageAndIsos() {
    ContentItemEntity image = contentItem("ubuntu-24.04");
    ContentItemEntity iso = contentItem("drivers.iso");
    busy.setContentItemId(image.getId());
    busy.setAttachedIsoItemIds(List.of(iso.getId(), UUID.randomUUID()));
    idle.setInstallIsoContentItemId(UUID.randomUUID());
    when(contentItems.findAllById(any())).thenReturn(List.of(image, iso));

    service.addTo(List.of(busy, idle));

    assertEquals("dogfood", busy.getDatacenterName());
    assertEquals("ubuntu-24.04", busy.getContentItemName());
    assertEquals(List.of("drivers.iso"), busy.getAttachedIsoNames());
    assertNull(idle.getInstallIsoName());
  }

  @Test
  void showsWhatIsClosedButAFailedVmCanBeDeleted() {
    VmActionPolicy policy = mock(VmActionPolicy.class);
    when(policy.closedActions(any()))
        .thenReturn(
            Map.of(
                busy.getId(),
                Set.of(VmAction.DELETE, VmAction.RESIZE),
                idle.getId(),
                Set.of(VmAction.DELETE)));
    service.setActions(VmActionPoliciesForTests.with(policy));
    busy.setStatus(VmStatus.ACTIVE);
    idle.setStatus(VmStatus.ERROR);

    service.addTo(List.of(busy, idle));

    assertEquals(List.of(VmAction.RESIZE, VmAction.DELETE), busy.getRestrictedActions());
    assertEquals(List.of(), idle.getRestrictedActions());
  }

  private JobEntity job(JobType type, JobStatus status) {
    JobEntity job = new JobEntity();
    job.setId(UUID.randomUUID());
    job.setJobType(type);
    job.setStatus(status);
    job.setTargetEntityId(busy.getId());
    return job;
  }

  private static ContentItemEntity contentItem(String name) {
    ContentItemEntity item = mock(ContentItemEntity.class);
    when(item.getId()).thenReturn(UUID.randomUUID());
    when(item.getName()).thenReturn(name);
    return item;
  }

  @Test
  void showsThePlacementGroup() {
    VmPlacementGroup group = new VmPlacementGroup().id(UUID.randomUUID()).name("db");
    VmPlacement placement = mock(VmPlacement.class);
    when(placement.groupsOf(List.of(busy.getId(), idle.getId())))
        .thenReturn(Map.of(busy.getId(), group));
    service.setPlacement(placement);

    service.addTo(List.of(busy, idle));

    assertEquals(group, busy.getPlacementGroup());
    assertNull(idle.getPlacementGroup());
  }

  @Test
  void showsTheGuaranteeOfATenantWithAShare() {
    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(grantId);
    when(grants.findAllById(any())).thenReturn(List.of(grant));
    busy.setSpec(new VmSpec().compute(new ComputeSpec().cpus(4).memorySizeMb(4096)));
    idle.setSpec(
        new VmSpec()
            .compute(new ComputeSpec().cpus(4).memorySizeMb(4096).guaranteedMemoryMb(4096L)));

    service.addTo(List.of(busy));
    assertNull(busy.getGuarantee());

    grant.setGuaranteedCpuPercent(50);
    service.addTo(List.of(busy, idle));
    assertEquals(
        new VmGuarantee().cpus(2.0).memoryMb(0L).ownCpus(false).ownMemory(false),
        busy.getGuarantee());
    assertEquals(
        new VmGuarantee().cpus(2.0).memoryMb(4096L).ownCpus(false).ownMemory(true),
        idle.getGuarantee());
  }
}
