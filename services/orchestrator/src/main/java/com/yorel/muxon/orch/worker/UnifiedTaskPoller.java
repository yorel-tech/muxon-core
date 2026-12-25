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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.worker.TaskRouter;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Polls the command queues and routes commands to the core-worker executors, in both editions.
 *
 * <p>Runs unless {@code muxon.worker.enabled=false}, which is for an instance that only serves gRPC
 * while other orchestrator instances carry out the commands.
 */
@Service
@ConditionalOnProperty(name = "muxon.worker.enabled", havingValue = "true", matchIfMissing = true)
public class UnifiedTaskPoller {

  private static final Logger log = LoggerFactory.getLogger(UnifiedTaskPoller.class);

  @Value("${muxon.worker.poll-batch-size:10}")
  private int pollBatchSize;

  @Value("${muxon.worker.stall-threshold-minutes:10}")
  private int stallThresholdMinutes;

  @Autowired private CommandQueue commandQueue;
  @Autowired private TaskRouter taskRouter;
  @Autowired private ClaimedCommands claimedCommands;
  @Autowired private VmCommandSlots vmCommands;

  @Scheduled(fixedDelayString = "${muxon.worker.poll-delay-ms:5000}")
  public void pollAllQueues() {
    try {
      fillVmSlots();
      for (EntityType type :
          List.of(
              EntityType.PROVIDER, EntityType.CONTENT_LIBRARY, EntityType.SUBNET, EntityType.VPC)) {
        List<CommandMessage> commands = commandQueue.pollCommands(type, pollBatchSize);
        if (commands.isEmpty()) {
          continue;
        }
        if (log.isDebugEnabled()) {
          log.debug("Worker claimed {} {} command(s)", commands.size(), type);
        }
        commands.forEach(cmd -> claimedCommands.add(cmd.id()));
        for (CommandMessage cmd : commands) {
          if (ProviderQueueCommands.isContentCopyCommand(cmd.queueType())) {
            claimedCommands.runUpload(cmd.id(), () -> taskRouter.route(cmd));
          } else {
            claimedCommands.run(cmd.id(), () -> taskRouter.route(cmd));
          }
        }
      }
    } catch (Exception e) {
      log.error("Error polling command queues", e);
    }
  }

  /**
   * Takes on as many VM commands as there are free slots. It runs on every poll and again whenever
   * a command finishes, so a long queue does not wait out the poll delay.
   */
  synchronized void fillVmSlots() {
    try {
      int free = Math.min(vmCommands.free(), pollBatchSize);
      if (free == 0) {
        return;
      }
      for (CommandMessage cmd : commandQueue.pollCommands(EntityType.VM, free)) {
        claimedCommands.add(cmd.id());
        vmCommands.run(
            cmd.entityId(),
            () -> claimedCommands.run(cmd.id(), () -> taskRouter.route(cmd)),
            this::fillVmSlots);
      }
    } catch (Exception e) {
      log.error("Error polling the VM command queue", e);
    }
  }

  @Scheduled(fixedDelay = 60000)
  public void resetStalledEntries() {
    try {
      int reset = commandQueue.resetStalledEntries(stallThresholdMinutes);
      if (reset > 0) {
        log.info("Reset {} stalled command queue entries for retry", reset);
      }
    } catch (Exception e) {
      log.error("Error resetting stalled entries", e);
    }
  }
}
