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

import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import com.yorel.muxon.spi.queue.CommandInterruptedException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Keeps the commands this process has claimed from being handed out again while they wait or run,
 * and runs library uploads and cleanups in order on a thread of their own, so that they do not hold
 * up other commands.
 *
 * <p>When the process stops, it gives back what it has not started and waits for the rest to end.
 */
@Component
@ConditionalOnProperty(name = "muxon.worker.enabled", havingValue = "true", matchIfMissing = true)
public class ClaimedCommands implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(ClaimedCommands.class);

  private final CommandQueue commandQueue;
  private final Duration shutdownGrace;
  private final Map<UUID, CommandMessage> claimed = new ConcurrentHashMap<>();
  private final Set<UUID> waiting = ConcurrentHashMap.newKeySet();
  private volatile boolean accepting = true;
  private final ExecutorService uploads =
      Executors.newSingleThreadExecutor(r -> daemon(r, "library-upload"));
  private final ScheduledExecutorService renewals =
      Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "command-claim-renewal"));

  public ClaimedCommands(
      CommandQueue commandQueue,
      @Value("${muxon.worker.claim-timeout-seconds:120}") long claimTimeoutSeconds,
      @Value("${muxon.worker.shutdown-grace-seconds:60}") long shutdownGraceSeconds) {
    this.commandQueue = commandQueue;
    this.shutdownGrace = Duration.ofSeconds(shutdownGraceSeconds);
    // Several renewals fit into the claim timeout, so that one that fails does no harm.
    long interval = TimeUnit.SECONDS.toMillis(claimTimeoutSeconds) / 6;
    renewals.scheduleWithFixedDelay(this::renew, interval, interval, TimeUnit.MILLISECONDS);
  }

  /** Records a command as in progress. {@link #run} or {@link #runUpload} must follow. */
  void add(CommandMessage command) {
    waiting.add(command.id());
    claimed.put(command.id(), command);
    if (!accepting) {
      giveBack(command);
    }
  }

  /** False once the process stops. No more commands may be claimed then. */
  boolean accepting() {
    return accepting;
  }

  private void giveBack(CommandMessage command) {
    if (!waiting.remove(command.id())) {
      return;
    }
    try {
      commandQueue.releaseClaim(command);
    } catch (RuntimeException e) {
      log.warn("Command {} waits for its claim to end: {}", command.id(), e.getMessage());
    } finally {
      claimed.remove(command.id());
    }
  }

  /**
   * Carries out a command. One that fails without having been ended is ended here. One that was
   * interrupted keeps its claim, which is no longer renewed, until another attempt takes it over.
   */
  void run(CommandMessage command, Runnable work) {
    if (!waiting.remove(command.id())) {
      return; // given back
    }
    try {
      new Checkpoint(command)
          .during(
              () -> {
                work.run();
                return null;
              });
    } catch (Exception e) {
      fail(command, e);
    } finally {
      claimed.remove(command.id());
    }
  }

  private void fail(CommandMessage command, Exception failure) {
    try {
      Interruptions.rethrow(failure);
      log.error("Command {} failed: {}", command.id(), failure.getMessage(), failure);
      commandQueue.markFailed(command, failure.getMessage());
    } catch (CommandInterruptedException e) {
      log.warn("Command {} is left for another attempt: {}", command.id(), e.getMessage());
    } catch (Exception e) {
      log.error("Could not record that command {} failed: {}", command.id(), e.getMessage(), e);
    }
  }

  void runUpload(CommandMessage command, Runnable work) {
    uploads.execute(() -> run(command, work));
  }

  void renew() {
    for (CommandMessage command : claimed.values()) {
      try {
        if (!commandQueue.renewClaim(command) && claimed.remove(command.id()) != null) {
          // It may also have ended a moment ago, so this is not necessarily a problem.
          log.debug("Command {} is no longer claimed by this worker", command.id());
        }
      } catch (Exception e) {
        log.warn("Failed to renew the claim on command {}: {}", command.id(), e.getMessage());
      }
    }
  }

  @Override
  public void start() {
    accepting = true;
  }

  @Override
  public boolean isRunning() {
    return accepting;
  }

  /** Runs before the connections to the database are closed. */
  @Override
  public void stop() {
    accepting = false;
    List.copyOf(claimed.values()).forEach(this::giveBack);
    if (!claimed.isEmpty()) {
      log.info(
          "Stopping: waiting up to {} seconds for {} command(s)",
          shutdownGrace.toSeconds(),
          claimed.size());
    }
    long deadline = System.nanoTime() + shutdownGrace.toNanos();
    try {
      while (!claimed.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(100);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!claimed.isEmpty()) {
      log.warn("Stopping: {} command(s) are left for another attempt", claimed.size());
    }
  }

  /**
   * An upload in progress is left to end with the process rather than interrupted, which would fail
   * its job. Its claim then lapses and the command is retried.
   */
  @PreDestroy
  void close() {
    renewals.shutdownNow();
    uploads.shutdown();
  }

  private static Thread daemon(Runnable work, String name) {
    Thread thread = new Thread(work, name);
    thread.setDaemon(true);
    return thread;
  }

  private final class Checkpoint implements CommandCheckpoint {

    private final CommandMessage command;
    private volatile Map<String, Object> state;

    private Checkpoint(CommandMessage command) {
      this.command = command;
      this.state = command.checkpoint();
    }

    @Override
    public Map<String, Object> state() {
      return state;
    }

    @Override
    public void save(Map<String, Object> newState) {
      try {
        commandQueue.saveCheckpoint(command, newState);
      } catch (CommandInterruptedException e) {
        throw e;
      } catch (RuntimeException e) {
        throw new CommandInterruptedException("The progress could not be stored", e);
      }
      state = Map.copyOf(newState);
    }
  }
}
