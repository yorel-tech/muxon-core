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

import com.yorel.muxon.spi.queue.CommandQueue;
import jakarta.annotation.PreDestroy;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Keeps the commands this process has claimed from being handed out again while they wait or run,
 * and runs library uploads and cleanups in order on a thread of their own, so that they do not hold
 * up other commands.
 */
@Component
@ConditionalOnProperty(
    name = "muxon.enterprise.enabled",
    havingValue = "false",
    matchIfMissing = true)
public class ClaimedCommands {

  private static final Logger log = LoggerFactory.getLogger(ClaimedCommands.class);
  private static final long RENEW_SECONDS = 60;

  private final CommandQueue commandQueue;
  private final Set<UUID> claimed = ConcurrentHashMap.newKeySet();
  private final ExecutorService uploads =
      Executors.newSingleThreadExecutor(r -> daemon(r, "library-upload"));
  private final ScheduledExecutorService renewals =
      Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "command-claim-renewal"));

  public ClaimedCommands(CommandQueue commandQueue) {
    this.commandQueue = commandQueue;
    renewals.scheduleWithFixedDelay(this::renew, RENEW_SECONDS, RENEW_SECONDS, TimeUnit.SECONDS);
  }

  /** Records a command as in progress. {@link #run} or {@link #runUpload} must follow. */
  void add(UUID commandId) {
    claimed.add(commandId);
  }

  void run(UUID commandId, Runnable work) {
    try {
      work.run();
    } catch (Exception e) {
      log.error("Task execution failed for command {}: {}", commandId, e.getMessage(), e);
    } finally {
      claimed.remove(commandId);
    }
  }

  void runUpload(UUID commandId, Runnable work) {
    uploads.execute(() -> run(commandId, work));
  }

  void renew() {
    for (UUID commandId : claimed) {
      try {
        commandQueue.renewClaim(commandId);
      } catch (Exception e) {
        log.warn("Failed to renew the claim on command {}: {}", commandId, e.getMessage());
      }
    }
  }

  /**
   * An upload in progress is left to end with the process rather than interrupted, which would fail
   * its job. Its claim then lapses and the command is retried.
   */
  @PreDestroy
  void stop() {
    renewals.shutdownNow();
    uploads.shutdown();
  }

  private static Thread daemon(Runnable work, String name) {
    Thread thread = new Thread(work, name);
    thread.setDaemon(true);
    return thread;
  }
}
