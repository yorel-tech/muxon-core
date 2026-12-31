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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;

class VmDayTwoTaskTest {

  private final CommandQueue commands = mock(CommandQueue.class);
  private final EntityEventQueue events = mock(EntityEventQueue.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final VmSnapshotRepository snapshots = mock(VmSnapshotRepository.class);
  private final TenantAwareVmProviderRegistry registry = mock(TenantAwareVmProviderRegistry.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final VmTaskExecutor executor = new VmTaskExecutor();
  private final VmEntity vm = new VmEntity();
  private final UUID commandId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(
        executor, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "taskEventQueue", mock(TaskEventQueue.class));
    ReflectionTestUtils.setField(executor, "entityEventQueue", events);
    ReflectionTestUtils.setField(executor, "vmRepository", vms);
    ReflectionTestUtils.setField(executor, "vmSnapshotRepository", snapshots);
    ReflectionTestUtils.setField(executor, "providerRegistry", registry);
    vm.setId(UUID.randomUUID());
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setExternalId("101");
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(registry.resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId()))
        .thenReturn(Optional.of(provider));
  }

  @Test
  void resizePublishesWhatWasAppliedEvenWhenItFails() {
    when(provider.resizeVm(any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                new VmResizeResult(4, null, Map.of(), "disk failed")));

    executor.execute(
        command(VmQueueCommands.RESIZE, Map.of("cpus", 4, "diskSizesMb", Map.of("1", 2048))));

    ArgumentCaptor<VmResizeRequest> request = ArgumentCaptor.forClass(VmResizeRequest.class);
    verify(provider).resizeVm(request.capture());
    assertEquals(Map.of(1, 2048L), request.getValue().diskSizesMb());
    assertEquals(Map.of("cpus", 4, "disk_sizes_mb", Map.of()), event(EntityEventTypes.VM_RESIZED));
    verify(commands).markFailed(any(CommandMessage.class), eq("disk failed"));
  }

  @Test
  void snapshotUsesAnIdBasedHypervisorName() {
    VmSnapshotEntity snapshot = snapshot();
    when(provider.createSnapshot(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.success(null)));

    executor.execute(
        command(
            VmQueueCommands.SNAPSHOT_CREATE, Map.of("snapshotId", snapshot.getId().toString())));

    ArgumentCaptor<VmSnapshotRequest> request = ArgumentCaptor.forClass(VmSnapshotRequest.class);
    verify(provider).createSnapshot(request.capture());
    assertEquals(
        VmSnapshotRequest.hypervisorName(snapshot.getId()), request.getValue().snapshotName());
    event(EntityEventTypes.VM_SNAPSHOT_CREATED);
    verify(commands).markCompleted(any(CommandMessage.class));
  }

  @Test
  void providerExceptionStillReportsTheFailure() {
    VmSnapshotEntity snapshot = snapshot();
    when(provider.revertSnapshot(any()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("boom")));

    executor.execute(
        command(
            VmQueueCommands.SNAPSHOT_REVERT, Map.of("snapshotId", snapshot.getId().toString())));

    event(EntityEventTypes.VM_SNAPSHOT_REVERT_FAILED);
  }

  private VmSnapshotEntity snapshot() {
    VmSnapshotEntity snapshot = new VmSnapshotEntity();
    snapshot.setId(UUID.randomUUID());
    snapshot.setName("s");
    when(snapshots.findById(snapshot.getId())).thenReturn(Optional.of(snapshot));
    return snapshot;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> event(String type) {
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(events)
        .publishEntityEvent(
            eq(EntityType.VM), eq(vm.getId()), eq(type), eq(commandId), payload.capture());
    return payload.getValue();
  }

  private CommandMessage command(String queueType, Map<String, Object> payload) {
    return CommandMessage.builder()
        .id(commandId)
        .queueType(queueType)
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(payload)
        .build();
  }
}
