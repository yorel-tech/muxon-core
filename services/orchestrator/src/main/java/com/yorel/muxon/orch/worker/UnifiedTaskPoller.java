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
import com.yorel.muxon.db.claims.DatabaseContact;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.worker.TaskRouter;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

  /** VM commands are polled apart from these, as slots become free. */
  private static final List<EntityType> OTHER_TYPES =
      List.of(
          EntityType.PROVIDER,
          EntityType.CONTENT_LIBRARY,
          EntityType.SUBNET,
          EntityType.VPC,
          EntityType.FABRIC_NETWORK,
          EntityType.PLUGIN_RESOURCE);

  /** By then every living worker has renewed its claims after an outage of the database. */
  private final Duration contactBeforeRelease;

  private final DatabaseContact contact;

  public UnifiedTaskPoller(
      @Value("${muxon.worker.claim-timeout-seconds:120}") long claimTimeoutSeconds) {
    Duration claimTimeout = Duration.ofSeconds(claimTimeoutSeconds);
    contactBeforeRelease = claimTimeout.dividedBy(2);
    contact = new DatabaseContact(claimTimeout.dividedBy(3), System::nanoTime);
  }

  @Value("${muxon.worker.poll-batch-size:10}")
  private int pollBatchSize;

  @Autowired private CommandQueue commandQueue;
  @Autowired private TaskRouter taskRouter;
  @Autowired private ClaimedCommands claimedCommands;
  @Autowired private VmCommandSlots vmCommands;

  /** Commands of a type that nobody polls would wait for ever without a word. */
  @PostConstruct
  void requireAllTypesPolled() {
    Set<EntityType> missing = new HashSet<>(taskRouter.routableTypes());
    missing.remove(EntityType.VM);
    OTHER_TYPES.forEach(missing::remove);
    if (!missing.isEmpty()) {
      throw new IllegalStateException("No poller picks up commands for " + missing);
    }
  }

  @Scheduled(fixedDelayString = "${muxon.worker.poll-delay-ms:5000}")
  public void pollAllQueues() {
    try {
      fillVmSlots();
      for (EntityType type : OTHER_TYPES) {
        if (!claimedCommands.accepting()) {
          return;
        }
        List<CommandMessage> commands = commandQueue.pollCommands(type, pollBatchSize);
        if (commands.isEmpty()) {
          continue;
        }
        if (log.isDebugEnabled()) {
          log.debug("Worker claimed {} {} command(s)", commands.size(), type);
        }
        commands.forEach(claimedCommands::add);
        for (CommandMessage cmd : commands) {
          if (ProviderQueueCommands.isContentCopyCommand(cmd.queueType())) {
            claimedCommands.runUpload(cmd, () -> taskRouter.route(cmd));
          } else {
            claimedCommands.run(cmd, () -> taskRouter.route(cmd));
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
      if (free == 0 || !claimedCommands.accepting()) {
        return;
      }
      for (CommandMessage cmd : commandQueue.pollCommands(EntityType.VM, free)) {
        claimedCommands.add(cmd);
        Runnable work = () -> claimedCommands.run(cmd, () -> taskRouter.route(cmd));
        if (VmQueueCommands.isLongTransfer(cmd.queueType())) {
          vmCommands.runApart(cmd.entityId(), work);
        } else {
          vmCommands.run(cmd.entityId(), work, this::fillVmSlots);
        }
      }
    } catch (Exception e) {
      log.error("Error polling the VM command queue", e);
    }
  }

  /** Takes over the work of workers that died: their claims are no longer renewed. */
  @Scheduled(fixedDelayString = "#{${muxon.worker.claim-timeout-seconds:120} * 1000 / 12}")
  public void releaseExpiredClaims() {
    try {
      int expired = commandQueue.countExpiredClaims();
      contact.reached();
      if (expired > 0 && contact.hasLasted(contactBeforeRelease)) {
        log.info(
            "Released {} queue entries whose worker is gone", commandQueue.releaseExpiredClaims());
      }
    } catch (Exception e) {
      contact.lost();
      log.error("Error releasing expired claims: {}", e.getMessage());
    }
  }
}
