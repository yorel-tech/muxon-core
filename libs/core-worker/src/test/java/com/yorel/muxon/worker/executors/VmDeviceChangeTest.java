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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.VmDevice;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmDeviceRequest;
import com.yorel.muxon.providers.VmDiskChangeRequest;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmNicChangeRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.ObjectMapper;

class VmDeviceChangeTest {

  private final CommandQueue commands = mock(CommandQueue.class);
  private final EntityEventQueue events = mock(EntityEventQueue.class);
  private final VmRepository vms = mock(VmRepository.class);
  private final TenantAwareVmProviderRegistry registry = mock(TenantAwareVmProviderRegistry.class);
  private final VmProvider provider = mock(VmProvider.class);
  private final PlacementStore placements = mock(PlacementStore.class);
  private final VmTaskExecutor executor = new VmTaskExecutor();
  private final VmEntity vm = new VmEntity();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(executor, "commandQueue", commands);
    ReflectionTestUtils.setField(
        executor, "transactions", TransactionOperations.withoutTransaction());
    ReflectionTestUtils.setField(executor, "taskEventQueue", mock(TaskEventQueue.class));
    ReflectionTestUtils.setField(executor, "entityEventQueue", events);
    ReflectionTestUtils.setField(executor, "vmRepository", vms);
    ReflectionTestUtils.setField(executor, "providerRegistry", registry);
    ReflectionTestUtils.setField(
        executor, "storageOverrideRepository", mock(StorageOverrideRepository.class));
    ReflectionTestUtils.setField(executor, "objectMapper", new ObjectMapper());
    ReflectionTestUtils.setField(executor, "placementStore", placements);
    vm.setId(UUID.randomUUID());
    vm.setExternalId("101");
    vm.setTenantDatacenterGrantId(UUID.randomUUID());
    vm.setSpec(
        "{\"storage\":{\"disks\":[{\"sizeMb\":1024,\"slot\":0},{\"sizeMb\":2048,\"slot\":3}]},"
            + "\"network\":{\"nics\":[{\"slot\":0},{\"slot\":1,\"macAddress\":\"02:00:00:00:00:01\"}]}}");
    when(vms.findById(vm.getId())).thenReturn(Optional.of(vm));
    when(registry.createContextForTenantDatacenter(vm.getTenantDatacenterGrantId()))
        .thenReturn(Optional.of(mock(ProviderContext.class)));
    when(registry.resolveProviderForTenantDatacenter(vm.getTenantDatacenterGrantId()))
        .thenReturn(Optional.of(provider));
    when(provider.id()).thenReturn("proxmox-1");
  }

  @Test
  void addsTheDiskRecordedInTheSlot() {
    when(provider.addDisk(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.success(null)));
    CommandMessage command = command("disk", "add", 3);

    executor.execute(command);

    ArgumentCaptor<VmDiskChangeRequest> sent = ArgumentCaptor.forClass(VmDiskChangeRequest.class);
    verify(provider).addDisk(sent.capture());
    assertEquals(3, sent.getValue().slot());
    assertEquals(2048, sent.getValue().sizeMb());
    verifyEvent(EntityEventTypes.VM_DEVICE_CHANGED);
    verify(commands).markCompleted(command);
  }

  @Test
  void removesTheNetworkCardByItsAddressAndPosition() {
    when(provider.removeNic(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.success(null)));

    executor.execute(command("nic", "remove", 1));

    ArgumentCaptor<VmNicChangeRequest> sent = ArgumentCaptor.forClass(VmNicChangeRequest.class);
    verify(provider).removeNic(sent.capture());
    assertEquals(1, sent.getValue().position());
    assertEquals(2, sent.getValue().nicCount());
    assertEquals("02:00:00:00:00:01", sent.getValue().macAddress());
  }

  @Test
  void reportsAChangeTheProviderRefused() {
    when(provider.removeDisk(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.failure("disk is busy")));
    CommandMessage command = command("disk", "remove", 3);

    executor.execute(command);

    verifyEvent(EntityEventTypes.VM_DEVICE_CHANGE_FAILED);
    verify(commands).markFailed(command, "disk is busy");
  }

  @Test
  void settlesTheSpecWhenTheChangeThrows() {
    when(provider.removeDisk(any())).thenThrow(new IllegalStateException("unreachable"));

    executor.execute(command("disk", "remove", 3));

    verifyEvent(EntityEventTypes.VM_DEVICE_CHANGE_FAILED);
    verify(commands).markFailed(any(CommandMessage.class), anyString());
  }

  private void verifyEvent(String type) {
    verify(events).publishEntityEvent(eq(EntityType.VM), eq(vm.getId()), eq(type), any(), any());
  }

  private CommandMessage command(String kind, String action, int slot) {
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType("VM_DEVICE_CHANGE_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vm.getId())
        .payload(Map.of("deviceKind", kind, "action", action, "slot", slot))
        .build();
  }

  private void hasDongle() {
    when(placements.vmDevices(List.of(vm.getId())))
        .thenReturn(
            List.of(
                new VmDevice(
                    vm.getId(),
                    1,
                    UUID.randomUUID(),
                    "dongle",
                    true,
                    "usb:dongle-a",
                    null,
                    "ADDING",
                    null)));
  }

  @Test
  void reportsTheNumberThatANewDeviceGot() {
    hasDongle();
    VmInfo info = mock(VmInfo.class);
    when(info.metadata()).thenReturn(Map.of(VmDeviceRequest.NUMBER, "3"));
    when(provider.addDevice(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.success(info)));

    executor.execute(command("device", "add", 1));

    ArgumentCaptor<VmDeviceRequest> sent = ArgumentCaptor.forClass(VmDeviceRequest.class);
    verify(provider).addDevice(sent.capture());
    assertEquals(
        new AttachedDevice("dongle", "usb:dongle-a", null, null), sent.getValue().device());
    verify(events)
        .publishEntityEvent(
            eq(EntityType.VM),
            eq(vm.getId()),
            eq(EntityEventTypes.VM_DEVICE_CHANGED),
            any(),
            eq(Map.of("device_kind", "device", "action", "add", "slot", "1", "number", "3")));
  }

  @Test
  void removesADeviceAndReportsWhatFailed() {
    hasDongle();
    when(provider.removeDevice(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.failure("busy")));
    CommandMessage command = command("device", "remove", 1);

    executor.execute(command);
    verifyEvent(EntityEventTypes.VM_DEVICE_CHANGE_FAILED);
    verify(commands).markFailed(command, "busy");

    CommandMessage gone = command("device", "remove", 7);
    executor.execute(gone);
    verify(commands).markFailed(gone, "The VM has no device in slot 7");
  }

  @Test
  void aFailedStartNamesTheUsbDevices() {
    hasDongle();
    when(provider.startVm(any()))
        .thenReturn(CompletableFuture.completedFuture(VmOperationResult.failure("Cannot start.")));
    CommandMessage start =
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType("VM_START_COMMAND")
            .entityType(EntityType.VM)
            .entityId(vm.getId())
            .payload(Map.of())
            .build();

    executor.execute(start);

    verify(commands)
        .markFailed(
            start,
            "Cannot start. The VM has USB devices (dongle). It cannot start while one of them is"
                + " not plugged into its server.");
  }
}
