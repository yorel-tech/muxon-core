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
package com.yorel.muxon.orch.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.worker.TaskRouter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WorkerEnabledTest {

  private final CommandQueue queue = mock(CommandQueue.class);
  private final TaskRouter router = mock(TaskRouter.class);
  private final ApplicationContextRunner orchestrator =
      new ApplicationContextRunner()
          // Registered as ready-made objects, so that Spring does not try to wire the mock router.
          .withInitializer(
              context -> {
                context.getBeanFactory().registerSingleton("commandQueue", queue);
                context.getBeanFactory().registerSingleton("taskRouter", router);
              })
          .withUserConfiguration(
              ClaimedCommands.class,
              VmCommandSlots.class,
              UnifiedTaskPoller.class,
              WorkerSettingsLogger.class);

  @Test
  void theWorkerRunsByDefault(CapturedOutput output) {
    orchestrator.run(context -> assertThat(context).hasSingleBean(UnifiedTaskPoller.class));

    assertThat(output).doesNotContain("muxon.enterprise.enabled", "muxon.worker.enabled");
  }

  @Test
  void theOldEnterpriseSettingDoesNotStopVmWork(CapturedOutput output) {
    CommandMessage createVm =
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType("VM_CREATE_COMMAND")
            .entityType(EntityType.VM)
            .entityId(UUID.randomUUID())
            .payload(Map.of())
            .metadata(Map.of())
            .build();
    when(queue.pollCommands(any(), anyInt())).thenReturn(List.of());
    when(queue.pollCommands(eq(EntityType.VM), anyInt()))
        .thenReturn(List.of(createVm))
        .thenReturn(List.of());

    orchestrator
        .withPropertyValues("muxon.enterprise.enabled=true")
        .run(
            context -> {
              context.getBean(UnifiedTaskPoller.class).pollAllQueues();
              // VM commands run on their own threads; wait before the context closes.
              verify(router, timeout(5000)).route(createVm);
            });

    assertThat(output).contains("muxon.enterprise.enabled is no longer used");
  }

  @Test
  void theWorkerCanBeSwitchedOff(CapturedOutput output) {
    orchestrator
        .withPropertyValues("muxon.worker.enabled=false")
        .run(
            context ->
                assertThat(context)
                    .hasNotFailed()
                    .doesNotHaveBean(UnifiedTaskPoller.class)
                    .doesNotHaveBean(ClaimedCommands.class)
                    .doesNotHaveBean(VmCommandSlots.class));

    assertThat(output).contains("this instance does not carry out commands");
  }
}
