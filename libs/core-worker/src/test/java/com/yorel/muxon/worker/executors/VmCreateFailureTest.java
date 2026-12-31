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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.Refusal;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.wiring.NodeBuildSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.ObjectMapper;

/** Any failure while a VM is created is reported, so the VM does not stay in PENDING. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VmCreateFailureTest {

  @Mock CommandQueue commandQueue;
  @Mock TaskEventQueue taskEventQueue;
  @Mock EntityEventQueue entityEventQueue;
  @Mock VmRepository vmRepository;
  @Mock ContentItemRepository contentItemRepository;
  @Mock StorageOverrideRepository storageOverrideRepository;
  @Mock SubnetRepository subnetRepository;
  @Mock TenantAwareVmProviderRegistry providerRegistry;
  @Mock PlacementStore placementStore;
  @Mock VmProvider provider;
  @Mock ProviderContext context;
  @Spy NodeBuildSlots nodeBuildSlots = new NodeBuildSlots(1, ExclusiveWork.withinProcess());
  @Spy ObjectMapper objectMapper = new ObjectMapper();
  @Spy TransactionOperations transactions = TransactionOperations.withoutTransaction();
  @InjectMocks VmTaskExecutor executor;
  @TempDir Path seeds;

  private final UUID vmId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final VmEntity vm = new VmEntity();
  private final CommandMessage command =
      CommandMessage.builder()
          .id(UUID.randomUUID())
          .queueType("VM_CREATE_COMMAND")
          .entityId(vmId)
          .build();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(executor, "seedStoragePath", seeds.toString());
    vm.setId(vmId);
    vm.setName("web");
    vm.setSpec("{}");
    vm.setTenantDatacenterGrantId(grantId);
    when(context.getMetadata()).thenReturn(Map.of("targetNode", "pve1"));
    when(vmRepository.findById(vmId)).thenReturn(Optional.of(vm));
    when(provider.id()).thenReturn("proxmox");
    when(providerRegistry.createContextForNewVm(eq(grantId), eq(vmId)))
        .thenReturn(Optional.of(context));
    when(providerRegistry.resolveProviderForTenantDatacenter(grantId))
        .thenReturn(Optional.of(provider));
  }

  @Test
  void aSubnetThatCannotBeUsedFailsTheVm() {
    UUID subnetId = UUID.randomUUID();
    vm.setSubnetId(subnetId);
    when(subnetRepository.findWithFabricById(subnetId)).thenReturn(Optional.empty());

    executor.execute(command);

    verifyFailed("was not found");
    verify(provider, never()).createVm(any());
  }

  @Test
  void anExceptionOfTheProviderFailsTheVm() {
    when(provider.createVm(any()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("no free VM id")));

    executor.execute(command);

    verifyFailed("no free VM id");
  }

  private void verifyFailed(String message) {
    verifyFailed("CREATION_FAILED", message);
  }

  @SuppressWarnings("unchecked")
  private void verifyFailed(String code, String message) {
    ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
    verify(entityEventQueue)
        .publishEntityEvent(
            eq(EntityType.VM),
            eq(vmId),
            eq(EntityEventTypes.VM_CREATION_FAILED),
            any(),
            payload.capture());
    assertEquals(code, payload.getValue().get("error_code"));
    verify(commandQueue).markFailed(eq(command), contains(message));
  }

  @Test
  void aVmThatNoNodeCanTakeFailsWithTheReason() {
    when(providerRegistry.createContextForNewVm(eq(grantId), eq(vmId)))
        .thenThrow(
            new NoNodeFitsException(
                new Refusal(
                    "web",
                    Map.of("pve1", List.of(new Refusal.Broken(Refusal.Rule.CPU_TYPE, "v3"))))));

    executor.execute(command);

    verifyFailed("PLACEMENT_IMPOSSIBLE", "pve1 (does not fit CPU type v3)");
  }
}
