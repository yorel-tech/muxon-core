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

import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Runs VM commands side by side, a fixed number at a time. Commands for one VM run one after
 * another in the order they were handed over, so that a delete cannot overtake the create before
 * it.
 */
@Component
@ConditionalOnProperty(name = "muxon.worker.enabled", havingValue = "true", matchIfMissing = true)
public class VmCommandSlots {

  private final int size;
  private final ExecutorService threads;
  private final ExecutorService transfers =
      Executors.newThreadPerTaskExecutor(
          Thread.ofPlatform().daemon().name("vm-transfer-", 0).factory());
  private final AtomicInteger taken = new AtomicInteger();
  private final Map<UUID, CompletableFuture<Void>> lastOfVm = new ConcurrentHashMap<>();

  public VmCommandSlots(@Value("${muxon.worker.vm-concurrency:12}") int size) {
    if (size < 1) {
      throw new IllegalArgumentException("muxon.worker.vm-concurrency must be at least 1");
    }
    this.size = size;
    this.threads =
        Executors.newFixedThreadPool(
            size,
            work -> {
              Thread thread = new Thread(work, "vm-command");
              thread.setDaemon(true);
              return thread;
            });
  }

  /**
   * Runs a command that can take hours apart from the others. It takes no slot, so that a few of
   * them cannot hold up everything else; how many run on a node is limited where they run.
   */
  void runApart(UUID vmId, Runnable work) {
    enqueue(vmId, work, transfers);
  }

  /** How many more commands can be taken on. */
  int free() {
    return Math.max(0, size - taken.get());
  }

  /**
   * @param vmId the VM the command is about
   * @param work the command; it handles its own failures
   * @param afterwards runs once the slot is free again
   */
  void run(UUID vmId, Runnable work, Runnable afterwards) {
    taken.incrementAndGet();
    CompletableFuture<Void> next = enqueue(vmId, work, threads);
    next.whenComplete(
        (result, failure) -> {
          taken.decrementAndGet();
          afterwards.run();
        });
  }

  private CompletableFuture<Void> enqueue(UUID vmId, Runnable work, Executor executor) {
    CompletableFuture<Void> next =
        lastOfVm.compute(
            vmId,
            (id, last) ->
                (last == null ? CompletableFuture.<Void>completedFuture(null) : last)
                    .handle((result, failure) -> (Void) null)
                    .thenRunAsync(work, executor));
    next.whenComplete((result, failure) -> lastOfVm.remove(vmId, next));
    return next;
  }

  @PreDestroy
  void stop() {
    threads.shutdown();
    transfers.shutdown();
  }
}
