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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.backup.Backup;
import com.yorel.muxon.providers.backup.BackupProvider;
import com.yorel.muxon.providers.backup.BackupRequest;
import com.yorel.muxon.providers.backup.NewVmRestore;
import com.yorel.muxon.providers.backup.RestoreNotStartedException;
import com.yorel.muxon.providers.backup.RestoredVm;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.NodeTransferSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.ObjectMapper;

class VmBackupTaskTest {

  private static final Instant MADE_AT = Instant.parse("2026-12-31T02:30:00Z");

  private final CommandQueue commands = mock(CommandQueue.class);
  private final EntityEventQueue events = mock(EntityEventQueue.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final TenantAwareVmProviderRegistry registry = mock(TenantAwareVmProviderRegistry.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final BackupProvider backups = mock(BackupProvider.class);
  private final VmTaskExecutor executor = new VmTaskExecutor();
  private final VmEntity vm = new VmEntity();
  private final UUID commandId = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final UUID backupId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    ProviderContext context = mock(ProviderContext.class);
    when(context.getMetadata()).thenReturn(Map.of("targetNode", "pve1"));
    ExclusiveWork alone = mock(ExclusiveWork.class);
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(
        executor, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "taskEventQueue", mock(TaskEventQueue.class));
    ReflectionTestUtils.setField(executor, "entityEventQueue", events);
    ReflectionTestUtils.setField(executor, "vmRepository", vms);
    ReflectionTestUtils.setField(executor, "providerRegistry", registry);
    ReflectionTestUtils.setField(
        executor,
        "backupCommands",
        new VmBackupCommands(
            registry,
            vms,
            mock(StorageOverrideRepository.class),
            new NodeTransferSlots(1, alone) {
              @Override
              public <T> T transfer(String node, Supplier<T> work) {
                return work.get();
              }
            },
            new ObjectMapper()));
    vm.setId(UUID.randomUUID());
    vm.setName("web");
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setExternalId("101");
    vm.setSpec("{\"compute\":{\"cpus\":1,\"memorySizeMb\":512}}");
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(vms.findHeldNumbers(providerId)).thenReturn(Set.of(105));
    when(registry.backupsOf(providerId)).thenReturn(Optional.of(backups));
    when(registry.resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId()))
        .thenReturn(Optional.of(provider));
    when(provider.id()).thenReturn("proxmox");
    when(registry.createContextForNewVm(any(), any(), org.mockito.ArgumentMatchers.anyLong()))
        .thenReturn(Optional.of(context));
    when(backups.backUp(any()))
        .thenReturn(new Backup("nas:backup/1", 101, MADE_AT, 42, true, null, false, "notes"));
  }

  @Test
  void theBackupIsReportedWithItsId() {
    run(VmQueueCommands.BACKUP, Map.of("storage", "nas", "protected", true));

    ArgumentCaptor<BackupRequest> request = ArgumentCaptor.forClass(BackupRequest.class);
    verify(backups).backUp(request.capture());
    assertEquals(101, request.getValue().vmid());
    assertTrue(request.getValue().isProtected());
    assertTrue(request.getValue().notes().contains(backupId.toString()));
    assertEquals(
        Map.of(
            "backup_id",
            backupId.toString(),
            "volume",
            "nas:backup/1",
            "size_bytes",
            42L,
            "made_at",
            MADE_AT.toString()),
        event(EntityEventTypes.VM_BACKUP_FINISHED));
    verify(commands).markCompleted(any(CommandMessage.class));
  }

  @Test
  void aFailedBackupOrDeletionLeavesTheVmAlone() {
    when(backups.backUp(any())).thenThrow(new IllegalStateException("disk full"));
    doThrow(new IllegalStateException("no permission")).when(backups).delete("nas:backup/1");

    run(VmQueueCommands.BACKUP, Map.of("storage", "nas"));
    run(VmQueueCommands.BACKUP_DELETE, Map.of("volume", "nas:backup/1"));

    assertEquals("disk full", event(EntityEventTypes.VM_BACKUP_FINISHED).get("error"));
    assertEquals("no permission", event(EntityEventTypes.VM_BACKUP_DELETED).get("error"));
    verify(commands).markFailed(any(CommandMessage.class), eq("disk full"));
    verify(events, never())
        .publishEntityEvent(any(), any(), eq(EntityEventTypes.VM_OPERATION_FAILED), any(), any());
  }

  @Test
  void aProviderWithoutBackupsIsNamedAsTheReason() {
    when(registry.backupsOf(providerId)).thenReturn(Optional.empty());

    run(VmQueueCommands.BACKUP, Map.of("storage", "nas"));

    verify(commands)
        .markFailed(any(CommandMessage.class), eq("This provider does not support backups"));
  }

  @Test
  void restoringOverAVmBacksItUpFirst() {
    run(VmQueueCommands.RESTORE, over());

    var order = org.mockito.Mockito.inOrder(backups);
    order.verify(backups).backUp(any());
    order.verify(backups).restoreOver(101, "nas:backup/0");
    assertEquals(backupId.toString(), event(EntityEventTypes.VM_BACKUP_FINISHED).get("backup_id"));
    assertEquals(
        Map.of("replaced", true, "spec", "{\"new\":1}"), event(EntityEventTypes.VM_RESTORED));
  }

  @Test
  void aVmIsNotReplacedWhenItsBackupFails() {
    when(backups.backUp(any())).thenThrow(new IllegalStateException("disk full"));

    run(VmQueueCommands.RESTORE, over());

    verify(backups, never()).restoreOver(org.mockito.ArgumentMatchers.anyInt(), any());
    assertEquals(
        Map.of("changed", false, "snapshots_deleted", false),
        event(EntityEventTypes.VM_RESTORE_FAILED));
  }

  @Test
  void aRestoreThatFailsSaysWhatIsLeftOfTheVm() {
    when(backups.restoreOver(101, "nas:backup/0"))
        .thenThrow(new RestoreNotStartedException("refused", true, null));
    run(VmQueueCommands.RESTORE, over());
    assertEquals(
        Map.of("changed", false, "snapshots_deleted", true),
        event(EntityEventTypes.VM_RESTORE_FAILED));
  }

  @Test
  void aRestoreThatFailsHalfWayLeavesABrokenVm() {
    when(backups.restoreOver(101, "nas:backup/0")).thenThrow(new IllegalStateException("io"));
    run(VmQueueCommands.RESTORE, over());
    assertEquals(true, event(EntityEventTypes.VM_RESTORE_FAILED).get("changed"));
  }

  @Test
  void aCopyAvoidsNumbersWithBackupsAndStartsOnlyWhenAsked() {
    vm.setExternalId(null);
    when(backups.restoreAsNew(any())).thenReturn(new RestoredVm(106, "pve1"));

    run(VmQueueCommands.RESTORE, Map.of("volume", "nas:backup/0"));

    ArgumentCaptor<NewVmRestore> request = ArgumentCaptor.forClass(NewVmRestore.class);
    verify(backups).restoreAsNew(request.capture());
    assertEquals(Set.of(105), request.getValue().heldNumbers());
    assertNull(request.getValue().diskStorage());
    assertEquals(Map.of("external_id", "106"), event(EntityEventTypes.VM_RESTORED));
    verify(provider, never()).startVm(any());
  }

  @Test
  void aCopyThatDoesNotStartIsKept() {
    vm.setExternalId(null);
    when(backups.restoreAsNew(any())).thenReturn(new RestoredVm(106, "pve1"));
    when(provider.startVm(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.failure("no memory")));

    run(VmQueueCommands.RESTORE, Map.of("volume", "nas:backup/0", "start", true));

    assertEquals(false, event(EntityEventTypes.VM_RESTORED).get("running"));
    verify(commands)
        .markFailed(
            any(CommandMessage.class), eq("The VM is restored but did not start: no memory"));
  }

  @Test
  void aRestoreThatLeavesNothingIsAFailedCreation() {
    vm.setExternalId(null);
    when(backups.restoreAsNew(any())).thenThrow(new IllegalStateException("gone"));

    run(VmQueueCommands.RESTORE, Map.of("volume", "nas:backup/0"));

    assertEquals("gone", event(EntityEventTypes.VM_CREATION_FAILED).get("message"));
  }

  @Test
  void aNodeNeedsAtLeastOneSlot() {
    ExclusiveWork work = mock(ExclusiveWork.class);
    assertThrows(IllegalArgumentException.class, () -> new NodeTransferSlots(0, work));
  }

  private static Map<String, Object> over() {
    return Map.of(
        "volume", "nas:backup/0", "replace", true, "specJson", "{\"new\":1}", "storage", "nas");
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> event(String type) {
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(events)
        .publishEntityEvent(
            eq(EntityType.VM), eq(vm.getId()), eq(type), eq(commandId), payload.capture());
    return payload.getValue();
  }

  private void run(String queueType, Map<String, Object> payload) {
    Map<String, Object> all = new HashMap<>(payload);
    all.put("providerId", providerId.toString());
    all.put("backupId", backupId.toString());
    executor.execute(
        CommandMessage.builder()
            .id(commandId)
            .queueType(queueType)
            .entityType(EntityType.VM)
            .entityId(vm.getId())
            .payload(all)
            .build());
  }
}
