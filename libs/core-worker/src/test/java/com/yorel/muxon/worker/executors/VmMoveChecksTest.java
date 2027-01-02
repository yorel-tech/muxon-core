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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveCheckRequest;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Answer;
import com.yorel.muxon.spi.queue.MoveCheckPayload.MovingVm;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Question;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class VmMoveChecksTest {

  private static final VmMoveNode PVE1 = new VmMoveNode(UUID.randomUUID(), "pve1");
  private static final VmMoveNode PVE2 = new VmMoveNode(UUID.randomUUID(), "pve2");

  private final UUID provider = UUID.randomUUID();
  private final MovingVm web = new MovingVm(UUID.randomUUID(), "100", PVE1.id());
  private final MovingVm db = new MovingVm(UUID.randomUUID(), "101", PVE2.id());
  private final TenantAwareVmProviderRegistry providers = mock();
  private final VmProvider hypervisor = mock();
  private final VmMoveChecks checks = new VmMoveChecks(providers);

  private Map<UUID, VmMoveCheck> ask(MovingVm... vms) {
    CommandMessage question =
        CommandMessage.builder()
            .queueType(ProviderQueueCommands.MOVE_CHECK)
            .entityType(EntityType.PROVIDER)
            .entityId(provider)
            .payload(new Question(List.of(vms), List.of(PVE1, PVE2)).toPayload())
            .build();
    return Answer.of(checks.answer(question)).checks();
  }

  @Test
  void asksForEachVmAboutTheOtherServers() {
    when(providers.getProviderById(provider.toString())).thenReturn(Optional.of(hypervisor));
    VmMoveCheck fits =
        new VmMoveCheck(true, List.of(), List.of(), Map.of(PVE2.id(), List.of("Full")), 7);
    when(hypervisor.checkMove(new VmMoveCheckRequest(web.id(), "100", List.of(PVE2))))
        .thenReturn(CompletableFuture.completedFuture(fits));
    VmMoveCheck stopped = new VmMoveCheck(false, List.of("ISO"), List.of(), Map.of(), 0);
    when(hypervisor.checkMove(new VmMoveCheckRequest(db.id(), "101", List.of(PVE1))))
        .thenReturn(CompletableFuture.completedFuture(stopped));

    assertEquals(Map.of(web.id(), fits, db.id(), stopped), ask(web, db));
  }

  @Test
  void oneVmThatCannotBeCheckedDoesNotHideTheOthers() {
    when(providers.getProviderById(provider.toString())).thenReturn(Optional.of(hypervisor));
    VmMoveCheck fits = new VmMoveCheck(true, List.of(), List.of(), Map.of(), 0);
    when(hypervisor.checkMove(any()))
        .thenAnswer(
            call -> {
              VmMoveCheckRequest asked = call.getArgument(0);
              return asked.vmId().equals(web.id())
                  ? CompletableFuture.failedFuture(new IllegalStateException("pve1 is off"))
                  : CompletableFuture.completedFuture(fits);
            });

    Map<UUID, VmMoveCheck> answers = ask(web, db);

    assertEquals(fits, answers.get(db.id()));
    assertEquals(1, answers.get(web.id()).obstacles().size());
  }

  @Test
  void aProviderThatIsGoneIsAnError() {
    when(providers.getProviderById(any())).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> ask(web));
  }
}
