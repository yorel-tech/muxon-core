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
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.customization.model.AnswerFileFormat;
import com.yorel.muxon.customization.model.InstallSpec;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.VmRepository;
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

/** The ISOs recorded on a VM follow what the worker did, not what was asked for. */
class VmEntityEventHandlerIsoTest {

  private final VmRepository vms = mock(VmRepository.class);
  private final ContentItemRepository contentItems = mock(ContentItemRepository.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final VmEntityEventHandler handler = new VmEntityEventHandler();
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(handler, "vmRepository", vms);
    ReflectionTestUtils.setField(handler, "contentItemRepository", contentItems);
    ReflectionTestUtils.setField(handler, "objectMapper", objectMapper);
    ReflectionTestUtils.setField(handler, "eventPublisher", mock(ApplicationEventPublisher.class));
    vm.setId(UUID.randomUUID());
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(contentItems.findAllById(any())).thenReturn(List.of());
  }

  @Test
  void attachedIsoIsRecordedOnce() {
    UUID isoId = UUID.randomUUID();
    Map<String, Object> payload = Map.of("iso_content_item_id", isoId.toString());

    handler.onIsoAttached(event(EntityEventTypes.VM_ISO_ATTACHED, payload));
    handler.onIsoAttached(event(EntityEventTypes.VM_ISO_ATTACHED, payload));

    assertEquals(List.of(isoId), vm.getAttachedIsoItemIds());
  }

  @Test
  void ejectedInstallIsoIsForgottenAndTheAnswerFileKept() {
    InstallSpec.AnswerFile answers =
        new InstallSpec.AnswerFile(AnswerFileFormat.PROXMOX, "encrypted");
    vm.setInstall(objectMapper.writeValueAsString(new InstallSpec(UUID.randomUUID(), answers)));

    handler.onIsoDetached(
        event(EntityEventTypes.VM_ISO_DETACHED, Map.of("device_name", "install")));

    InstallSpec install = objectMapper.readValue(vm.getInstall(), InstallSpec.class);
    assertNull(install.isoItemId());
    assertEquals(answers, install.answerFile());
  }

  @Test
  void detachedIsoIsFoundByItsDevice() {
    UUID kept = UUID.randomUUID();
    ContentItemEntity detached = mock(ContentItemEntity.class);
    when(detached.getId()).thenReturn(UUID.randomUUID());
    when(detached.getMetadata()).thenReturn(Map.of("deviceName", "sdb"));
    vm.setAttachedIsoItemIds(List.of(kept, detached.getId()));
    when(contentItems.findAllById(any())).thenReturn(List.of(detached));

    handler.onIsoDetached(event(EntityEventTypes.VM_ISO_DETACHED, Map.of("device_name", "sdb")));

    assertEquals(List.of(kept), vm.getAttachedIsoItemIds());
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
