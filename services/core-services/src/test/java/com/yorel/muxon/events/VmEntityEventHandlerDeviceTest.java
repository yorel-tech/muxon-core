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

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.placement.VmPlacement;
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

/** The disks and network cards recorded on a VM follow what the worker did. */
class VmEntityEventHandlerDeviceTest {

  private final VmRepository vms = mock(VmRepository.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmEntityEventHandler handler = new VmEntityEventHandler();
  private final VmEntity vm = new VmEntity();
  private final UUID first = UUID.randomUUID();
  private final UUID second = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(handler, "eventPublisher", mock(ApplicationEventPublisher.class));
    vm.setId(UUID.randomUUID());
    vm.setStatus(VmStatus.ACTIVE);
    vm.setSubnetId(first);
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
  }

  @Test
  void addedDiskLosesItsState() {
    disks("adding");

    handler.onDeviceChanged(event("disk", "add", 1));

    assertNull(spec().getStorage().getDisks().get(1).getState());
  }

  @Test
  void diskThatCouldNotBeAddedIsDroppedAndTheVmStaysAsItWas() {
    disks("adding");

    handler.onDeviceChangeFailed(event("disk", "add", 1));

    assertEquals(1, spec().getStorage().getDisks().size());
    assertEquals(VmStatus.ACTIVE, vm.getStatus());
  }

  @Test
  void removedDiskIsDropped() {
    disks("removing");

    handler.onDeviceChanged(event("disk", "remove", 1));

    assertEquals(1, spec().getStorage().getDisks().size());
  }

  @Test
  void diskThatCouldNotBeRemovedStays() {
    disks("removing");

    handler.onDeviceChangeFailed(event("disk", "remove", 1));

    assertEquals(2, spec().getStorage().getDisks().size());
    assertNull(spec().getStorage().getDisks().get(1).getState());
  }

  @Test
  void removingThePrimaryCardMovesTheVmToTheNextOne() {
    vm.setSpec(
        "{\"network\":{\"nics\":[{\"isPrimary\":true,\"slot\":0,\"subnetId\":\""
            + first
            + "\",\"state\":\"removing\"},{\"isPrimary\":false,\"slot\":1,\"subnetId\":\""
            + second
            + "\"}]}}");

    handler.onDeviceChanged(event("nic", "remove", 0));

    assertEquals(second, vm.getSubnetId());
    assertEquals(true, spec().getNetwork().getNics().getFirst().getIsPrimary());
  }

  private void disks(String state) {
    vm.setSpec(
        "{\"storage\":{\"disks\":[{\"sizeMb\":1,\"slot\":0},{\"sizeMb\":2,\"slot\":1,\"state\":\""
            + state
            + "\"}]}}");
  }

  private VmSpec spec() {
    return objectMapper.readValue(vm.getSpec(), VmSpec.class);
  }

  private EntityEventMessage event(String kind, String action, int slot) {
    return event(Map.of("device_kind", kind, "action", action, "slot", String.valueOf(slot)));
  }

  private EntityEventMessage event(Map<String, Object> payload) {
    return EntityEventMessage.builder()
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .eventType(EntityEventTypes.VM_DEVICE_CHANGED)
        .payload(payload)
        .build();
  }

  @Test
  void devicesOfTheServerAreKeptOrFreed() {
    VmPlacement placement = mock(VmPlacement.class);
    handler.setPlacement(placement);
    vm.setSpec("{\"devices\":[{\"type\":\"gpu\",\"count\":1}]}");
    when(placement.specDevices(vm.getId()))
        .thenReturn(List.of(new DeviceRequest().type("gpu").count(2)), (List<DeviceRequest>) null);
    EntityEventMessage added =
        event(Map.of("device_kind", "device", "action", "add", "slot", "1", "number", "4"));

    handler.onDeviceChanged(added);
    verify(placement).finish(vm.getId(), 1, true, 4);
    assertEquals(2, spec().getDevices().getFirst().getCount());

    handler.onDeviceChangeFailed(event("device", "add", 1));
    verify(placement).finish(vm.getId(), 1, false, null);
    assertEquals(true, spec().getDevices() == null || spec().getDevices().isEmpty());

    handler.onDeviceChanged(event("device", "remove", 2));
    verify(placement).finish(vm.getId(), 2, false, null);
    handler.onDeviceChangeFailed(event("device", "remove", 3));
    verify(placement).finish(vm.getId(), 3, true, null);
  }
}
