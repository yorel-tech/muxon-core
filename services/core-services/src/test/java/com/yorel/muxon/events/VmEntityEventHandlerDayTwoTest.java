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
package com.yorel.muxon.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.model.VmSnapshotStatus;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.services.backup.VmBackupEvent;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

class VmEntityEventHandlerDayTwoTest {

  private final VmRepository vms = mock(VmRepository.class);
  private final VmSnapshotRepository snapshots = mock(VmSnapshotRepository.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmEntityEventHandler handler = new VmEntityEventHandler();
  private final ApplicationEventPublisher published = mock(ApplicationEventPublisher.class);
  private final VmEntity vm = new VmEntity();
  private final VmSnapshotEntity snapshot = new VmSnapshotEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "snapshotRepository", snapshots);
    ReflectionTestUtils.setField(handler, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(handler, "eventPublisher", published);
    vm.setId(UUID.randomUUID());
    vm.setStatus(VmStatus.STOPPED);
    vm.setSpec(
        "{\"compute\":{\"cpus\":4,\"memorySizeMb\":4096},"
            + "\"storage\":{\"disks\":[{\"sizeMb\":10240}]}}");
    vm.setReservedSpec(vm.getSpec());
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    snapshot.setId(UUID.randomUUID());
    snapshot.setStatus(VmSnapshotStatus.REVERTING);
    snapshot.setVmSpec("{\"compute\":{\"cpus\":1,\"memorySizeMb\":1024}}");
    when(snapshots.findById(snapshot.getId())).thenReturn(Optional.of(snapshot));
  }

  @Test
  void recordsOnlyWhatAResizeApplied() {
    handler.onResized(
        event(EntityEventTypes.VM_RESIZED, Map.of("cpus", 8, "disk_sizes_mb", Map.of("0", 20480))));

    var spec = objectMapper.readTree(vm.getSpec());
    assertEquals(8, spec.path("compute").path("cpus").asInt());
    assertEquals(4096, spec.path("compute").path("memorySizeMb").asInt());
    assertEquals(20480, spec.path("storage").path("disks").path(0).path("sizeMb").asInt());
    assertNull(vm.getReservedSpec());
  }

  @Test
  void revertRecordsTheVmAsItWasAndItsPowerState() {
    vm.setAttachedIsoItemIds(List.of(UUID.randomUUID()));

    handler.onSnapshotReverted(snapshotEvent(Map.of("power_state", "ON")));

    assertEquals(snapshot.getVmSpec(), vm.getSpec());
    assertNull(vm.getAttachedIsoItemIds());
    assertNull(vm.getReservedSpec());
    assertEquals(VmStatus.ACTIVE, vm.getStatus());
    assertEquals(VmPowerState.ON, vm.getPowerState());
    assertEquals(VmSnapshotStatus.AVAILABLE, snapshot.getStatus());
  }

  @Test
  void aVmReplacedByABackupHasItsSizeAndNoSnapshots() {
    handler.onRestored(
        event(EntityEventTypes.VM_RESTORED, Map.of("replaced", true, "spec", "{\"a\":1}")));

    assertEquals("{\"a\":1}", vm.getSpec());
    assertNull(vm.getReservedSpec());
    assertEquals(VmStatus.STOPPED, vm.getStatus());
    verify(snapshots).deleteAllByVmId(vm.getId());
  }

  @Test
  void aCopyKnowsWhereItIsAndWhetherItRuns() {
    UUID node = UUID.randomUUID();
    String spec = vm.getSpec();

    handler.onRestored(
        event(
            EntityEventTypes.VM_RESTORED,
            Map.of("external_id", "106", "node_id", node.toString(), "running", true)));

    assertEquals("106", vm.getExternalId());
    assertEquals(node, vm.getNodeId());
    assertEquals(VmStatus.ACTIVE, vm.getStatus());
    assertEquals(VmPowerState.ON, vm.getPowerState());
    assertEquals(spec, vm.getSpec());
  }

  @Test
  void aFailedRestoreBreaksTheVmOnlyWhenItsDisksAreGone() {
    handler.onRestoreFailed(
        event(
            EntityEventTypes.VM_RESTORE_FAILED,
            Map.of("changed", false, "snapshots_deleted", false)));
    assertEquals(VmStatus.STOPPED, vm.getStatus());
    assertNull(vm.getReservedSpec());
    verify(snapshots, never()).deleteAllByVmId(any());

    handler.onRestoreFailed(
        event(
            EntityEventTypes.VM_RESTORE_FAILED,
            Map.of("changed", true, "snapshots_deleted", true)));
    assertEquals(VmStatus.ERROR, vm.getStatus());
    verify(snapshots).deleteAllByVmId(vm.getId());
  }

  @Test
  void theOutcomeOfABackupIsPublished() {
    UUID backup = UUID.randomUUID();
    handler.onBackupFinished(
        event(
            EntityEventTypes.VM_BACKUP_FINISHED,
            Map.of(
                "backup_id",
                backup.toString(),
                "volume",
                "nas:backup/1",
                "size_bytes",
                42,
                "made_at",
                "2026-12-31T02:30:00Z")));
    handler.onBackupDeleted(
        event(
            EntityEventTypes.VM_BACKUP_DELETED,
            Map.of("backup_id", backup.toString(), "error", "no permission")));

    verify(published)
        .publishEvent(
            new VmBackupEvent(
                VmBackupEvent.Kind.MADE,
                vm.getId(),
                backup,
                "nas:backup/1",
                42L,
                Instant.parse("2026-12-31T02:30:00Z"),
                null));
    verify(published)
        .publishEvent(
            new VmBackupEvent(
                VmBackupEvent.Kind.DELETED, vm.getId(), backup, null, null, null, "no permission"));
  }

  @Test
  void failedRevertLeavesTheVmAlone() {
    String spec = vm.getSpec();

    handler.onSnapshotRevertFailed(snapshotEvent(Map.of()));

    assertEquals(spec, vm.getSpec());
    assertEquals(VmStatus.STOPPED, vm.getStatus());
    assertNull(vm.getReservedSpec());
    assertEquals(VmSnapshotStatus.AVAILABLE, snapshot.getStatus());
  }

  @Test
  void snapshotStatusFollowsTheWorker() {
    handler.onSnapshotCreateFailed(snapshotEvent(Map.of()));
    assertEquals(VmSnapshotStatus.ERROR, snapshot.getStatus());
    handler.onSnapshotCreated(snapshotEvent(Map.of()));
    assertEquals(VmSnapshotStatus.AVAILABLE, snapshot.getStatus());
    handler.onSnapshotDeleted(snapshotEvent(Map.of()));
    verify(snapshots).delete(snapshot);
  }

  @Test
  void aFailedDeleteDoesNotMakeAFailedSnapshotUsable() {
    handler.onSnapshotCreateFailed(snapshotEvent(Map.of()));
    handler.onSnapshotDeleteFailed(snapshotEvent(Map.of()));
    assertEquals(VmSnapshotStatus.ERROR, snapshot.getStatus());

    handler.onSnapshotCreated(snapshotEvent(Map.of()));
    handler.onSnapshotDeleteFailed(snapshotEvent(Map.of()));
    assertEquals(VmSnapshotStatus.AVAILABLE, snapshot.getStatus());
  }

  @Test
  void aFailedDeletionIsIgnoredOnceTheVmIsDeleted() {
    EntityEventMessage failed =
        event(EntityEventTypes.VM_DELETION_FAILED, Map.of("message", "VM not found"));
    handler.onDeletionFailed(failed);
    assertEquals(VmStatus.ERROR, vm.getStatus());

    handler.onDeleted(event(EntityEventTypes.VM_DELETED, Map.of()));
    handler.onDeletionFailed(failed);
    assertEquals(VmStatus.DELETED, vm.getStatus());
  }

  private EntityEventMessage snapshotEvent(Map<String, Object> extra) {
    var payload = new java.util.HashMap<>(extra);
    payload.put("snapshot_id", snapshot.getId().toString());
    return event("snapshot", payload);
  }

  private EntityEventMessage event(String type, Map<String, Object> payload) {
    return EntityEventMessage.builder()
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .eventType(type)
        .payload(payload)
        .build();
  }

  @Test
  void aRevertDoesNotBringDevicesBackOrTakeThemAway() {
    snapshot.setVmSpec("{\"devices\":[{\"type\":\"gpu\",\"count\":1}]}");
    handler.onSnapshotReverted(snapshotEvent(Map.of("power_state", "OFF")));
    assertEquals(0, objectMapper.readTree(vm.getSpec()).path("devices").size());

    vm.setSpec("{\"devices\":[{\"type\":\"dongle\",\"count\":1}]}");
    handler.onSnapshotReverted(snapshotEvent(Map.of("power_state", "OFF")));
    assertEquals(
        "dongle",
        objectMapper.readTree(vm.getSpec()).path("devices").path(0).path("type").asString());
  }
}
