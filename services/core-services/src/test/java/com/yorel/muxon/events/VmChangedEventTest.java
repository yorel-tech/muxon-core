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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

/** Every recorded VM change is announced once, with the VM as it is afterwards. */
class VmChangedEventTest {

  private static final String SPEC = "{\"compute\":{\"cpus\":2,\"memorySizeMb\":2048}}";

  private final VmRepository vms = mock(VmRepository.class);
  private final List<Object> published = new ArrayList<>();
  private final VmEntityEventHandler handler = new VmEntityEventHandler();
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    ApplicationEventPublisher publisher = published::add;
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "eventPublisher", publisher);
    ReflectionTestUtils.setField(handler, "objectMapper", new ObjectMapper());
    ReflectionTestUtils.setField(handler, "snapshotRepository", mock(VmSnapshotRepository.class));
    vm.setId(UUID.randomUUID());
    vm.setName("web-1");
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setStackId(UUID.randomUUID());
    vm.setSpec(SPEC);
    vm.setStatus(VmStatus.PENDING);
    vm.setPowerState(VmPowerState.UNKNOWN);
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
  }

  @Test
  void createdVmIsAnnouncedWithItsPlaceAndSize() {
    handler.onCreated(event(EntityEventTypes.VM_CREATED, Map.of("external_id", "101")));

    VmChangedEvent event = onlyEvent();
    assertEquals(vm.getId(), event.vmId());
    assertEquals(vm.getTenantDatacenterGrantId(), event.tenantDatacenterGrantId());
    assertEquals(vm.getStackId(), event.stackId());
    assertEquals("web-1", event.name());
    assertEquals("101", event.externalId());
    assertEquals(SPEC, event.spec());
    assertEquals(VmStatus.ACTIVE, event.status());
    assertEquals(VmPowerState.ON, event.powerState());
    assertEquals(vm.getUpdatedAt(), event.occurredAt());
  }

  @Test
  void stopStartAndDeleteAreAnnounced() {
    handler.onPowerOff(event(EntityEventTypes.VM_POWER_OFF, Map.of()));
    handler.onPowerOn(event(EntityEventTypes.VM_POWER_ON, Map.of()));
    handler.onDeleted(event(EntityEventTypes.VM_DELETED, Map.of()));

    assertEquals(
        List.of(VmStatus.STOPPED, VmStatus.ACTIVE, VmStatus.DELETED),
        published.stream().map(e -> ((VmChangedEvent) e).status()).toList());
  }

  @Test
  void resizeIsAnnouncedWithTheNewSize() {
    handler.onResized(event(EntityEventTypes.VM_RESIZED, Map.of("cpus", 4)));

    assertTrue(onlyEvent().spec().contains("\"cpus\":4"), onlyEvent().spec());
  }

  @Test
  void failedCreateIsAnnouncedAsNotOnTheHypervisor() {
    handler.onCreationFailed(
        event(EntityEventTypes.VM_CREATION_FAILED, Map.of("message", "no space")));

    assertEquals(VmStatus.ERROR, onlyEvent().status());
    assertNull(onlyEvent().externalId());
  }

  @Test
  void unknownVmIsNotAnnounced() {
    when(vms.findById(vm.getId())).thenReturn(Optional.empty());

    handler.onPowerOff(event(EntityEventTypes.VM_POWER_OFF, Map.of()));

    assertTrue(published.isEmpty());
  }

  @Test
  void vmIsSavedBeforeItIsAnnounced() {
    ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    ReflectionTestUtils.setField(handler, "eventPublisher", publisher);

    handler.onPowerOff(event(EntityEventTypes.VM_POWER_OFF, Map.of()));

    InOrder order = inOrder(vms, publisher);
    order.verify(vms).save(vm);
    order.verify(publisher).publishEvent(ArgumentCaptor.forClass(Object.class).capture());
  }

  private VmChangedEvent onlyEvent() {
    assertEquals(1, published.size());
    return (VmChangedEvent) published.get(0);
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
