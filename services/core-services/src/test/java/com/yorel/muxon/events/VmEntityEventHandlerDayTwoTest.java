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
import static org.mockito.Mockito.mock;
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
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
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
  private final VmEntity vm = new VmEntity();
  private final VmSnapshotEntity snapshot = new VmSnapshotEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "snapshotRepository", snapshots);
    ReflectionTestUtils.setField(handler, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(handler, "eventPublisher", mock(ApplicationEventPublisher.class));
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
}
