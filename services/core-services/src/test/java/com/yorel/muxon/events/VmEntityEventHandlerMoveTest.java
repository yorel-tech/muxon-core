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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

class VmEntityEventHandlerMoveTest {

  private final UUID moveId = UUID.randomUUID();
  private final UUID from = UUID.randomUUID();
  private final UUID to = UUID.randomUUID();
  private final VmRepository vms = mock(VmRepository.class);
  private final VmMoves moves = mock(VmMoves.class);
  private final PlacementStore store = mock(PlacementStore.class);
  private final VmEntityEventHandler handler = new VmEntityEventHandler();
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "eventPublisher", mock(ApplicationEventPublisher.class));
    ReflectionTestUtils.setField(handler, "moves", moves);
    ReflectionTestUtils.setField(handler, "placementStore", store);
    vm.setId(UUID.randomUUID());
    vm.setNodeId(from);
    vm.setStatus(VmStatus.STOPPED);
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
  }

  private void ended(VmMove.State state, UUID nodeId, String error) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("move_id", moveId.toString());
    payload.put("state", state.name());
    if (nodeId != null) {
      payload.put("node_id", nodeId.toString());
    }
    if (error != null) {
      payload.put("error", error);
    }
    handler.onMoveEnded(
        EntityEventMessage.builder()
            .id(UUID.randomUUID())
            .eventType(EntityEventTypes.VM_MOVE_ENDED)
            .entityType(EntityType.VM)
            .entityId(vm.getId())
            .payload(payload)
            .build());
  }

  @Test
  void aMovedVmIsOnItsNewServerWithItsNewDevicesAndStillStopped() {
    VmMove move = mock(VmMove.class);
    List<HeldDevice> devices = List.of(new HeldDevice(UUID.randomUUID(), "gpu", "0000:02:00.0"));
    when(move.devices()).thenReturn(devices);
    when(moves.find(moveId)).thenReturn(Optional.of(move));

    ended(VmMove.State.DONE, to, null);

    assertEquals(to, vm.getNodeId());
    assertEquals(VmStatus.STOPPED, vm.getStatus());
    verify(store).saveDevices(new PlacedVm(vm.getId(), to, 0, 0, null, devices));
    verify(moves).end(moveId, VmMove.State.DONE, null);
    verify(vms).forgetTuning(vm.getId());
  }

  @Test
  void aFailedMoveLeavesTheVmAsItWas() {
    vm.setStatus(VmStatus.ACTIVE);

    ended(VmMove.State.FAILED, null, "aborted");

    assertEquals(from, vm.getNodeId());
    assertEquals(VmStatus.ACTIVE, vm.getStatus());
    verify(store, never()).saveDevices(any());
    verify(moves).end(moveId, VmMove.State.FAILED, "aborted");
    verify(vms, never()).forgetTuning(any());
  }
}
