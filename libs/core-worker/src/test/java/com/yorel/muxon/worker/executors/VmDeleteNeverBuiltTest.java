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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.VmDeletionResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.support.TransactionOperations;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VmDeleteNeverBuiltTest {

  @Mock CommandQueue commandQueue;
  @Mock TaskEventQueue taskEventQueue;
  @Mock EntityEventQueue entityEventQueue;
  @Mock VmRepository vmRepository;
  @Mock JobRepository jobRepository;
  @Mock TenantAwareVmProviderRegistry providerRegistry;
  @Mock VmProvider provider;
  @Spy TransactionOperations transactions = TransactionOperations.withoutTransaction();
  @InjectMocks VmTaskExecutor executor;

  private final UUID vmId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final VmEntity vm = new VmEntity();
  private final CommandMessage command =
      CommandMessage.builder()
          .id(UUID.randomUUID())
          .queueType("VM_DELETE_COMMAND")
          .entityId(vmId)
          .build();

  @BeforeEach
  void setUp() {
    vm.setId(vmId);
    vm.setTenantDatacenterGrantId(grantId);
    when(vmRepository.findById(vmId)).thenReturn(Optional.of(vm));
    when(providerRegistry.resolveProviderForTenantDatacenter(grantId))
        .thenReturn(Optional.of(provider));
    providerAnswers(VmDeletionResult.failure("VM not found"));
  }

  private void providerAnswers(VmDeletionResult result) {
    when(provider.deleteVm(any())).thenReturn(CompletableFuture.completedFuture(result));
  }

  private void verifyEvent(String type) {
    verify(entityEventQueue)
        .publishEntityEvent(eq(EntityType.VM), eq(vmId), eq(type), any(), any());
  }

  @Test
  void deletesAVmThatWasNeverBuilt() {
    executor.processVmDeleteCommand(command);

    verifyEvent(EntityEventTypes.VM_DELETED);
    verify(commandQueue, never()).markFailed(any(CommandMessage.class), any());
  }

  @Test
  void deletesAVmThatWasNeverBuiltWhenItsProviderIsGone() {
    when(providerRegistry.resolveProviderForTenantDatacenter(grantId)).thenReturn(Optional.empty());

    executor.processVmDeleteCommand(command);

    verifyEvent(EntityEventTypes.VM_DELETED);
  }

  @Test
  void keepsAVmThatIsOnAHypervisorWhenTheProviderFails() {
    vm.setExternalId("100");

    executor.processVmDeleteCommand(command);

    verifyEvent(EntityEventTypes.VM_DELETION_FAILED);
    verify(commandQueue).markFailed(any(CommandMessage.class), eq("VM not found"));
  }

  @Test
  void leavesTheHypervisorAloneWhenTheVmIsAlreadyDeleted() {
    vm.setExternalId("100");
    vm.setStatus(VmStatus.DELETED);

    executor.processVmDeleteCommand(command);

    verify(provider, never()).deleteVm(any());
    verify(entityEventQueue, never()).publishEntityEvent(any(), any(), any(), any(), any());
    verify(commandQueue, never()).markFailed(any(CommandMessage.class), any());
    verify(commandQueue).markCompleted(any(CommandMessage.class));
  }

  @Test
  void keepsAVmThatIsStillBeingBuilt() {
    JobEntity create = mock(JobEntity.class);
    when(create.getJobType()).thenReturn(JobType.VM_CREATE);
    when(jobRepository.findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(any(), any()))
        .thenReturn(List.of(create));

    executor.processVmDeleteCommand(command);

    verifyEvent(EntityEventTypes.VM_DELETION_FAILED);
  }
}
