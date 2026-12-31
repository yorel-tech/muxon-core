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
package com.yorel.muxon.providers.proxmox;

import com.yorel.muxon.spi.work.ExclusiveWork;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Serializes cluster SDN applies for one provider and coalesces concurrent work.
 *
 * <p>SDN apply ({@code PUT /cluster/sdn}) is cluster-wide: concurrent provisions must never
 * interleave it, and a second provision whose mutations landed before an in-flight apply started
 * must join that apply instead of issuing its own. Callers claim a generation before mutating,
 * mutate outside this class, then {@link #awaitApplied} the generation:
 *
 * <pre>
 *   long gen = coordinator.nextGeneration();
 *   // ... ensure VNet/subnet (idempotent, safe to overlap) ...
 *   coordinator.awaitApplied(gen, () -> { applySdn(); pollTask(); verify(); return null; });
 * </pre>
 *
 * <p>One instance is held per provider instance (cached per provider UUID upstream). Applies of
 * other instances and other copies of Muxon are kept out by a claim on the cluster. The apply
 * callable runs on the applier's thread; joiners block on its future. A failed apply fails every
 * waiter with the same cause so the worker retry path re-enqueues.
 */
public final class ProxmoxSdnApplyCoordinator {

  private final AtomicLong mutationGeneration = new AtomicLong();
  private final Supplier<ExclusiveWork.Claim> claimApply;
  private long appliedGeneration;
  private CompletableFuture<Long> inFlight;

  /**
   * @param claimApply waits until no other copy of Muxon applies the SDN of this cluster
   */
  public ProxmoxSdnApplyCoordinator(Supplier<ExclusiveWork.Claim> claimApply) {
    this.claimApply = claimApply;
  }

  /** Claims the generation covering the caller's upcoming mutations. */
  public synchronized long nextGeneration() {
    return mutationGeneration.incrementAndGet();
  }

  /**
   * Runs {@code apply} unless an apply already covering {@code generation} completed.
   *
   * @param generation generation claimed via {@link #nextGeneration} before mutating
   * @param apply the apply + poll + convergence verification; runs at most once per generation
   *     advance and never overlaps another apply for this coordinator
   */
  public void awaitApplied(long generation, Callable<Void> apply) throws Exception {
    while (true) {
      CompletableFuture<Long> waiter;
      synchronized (this) {
        if (appliedGeneration >= generation) {
          return;
        }
        if (inFlight == null) {
          inFlight = new CompletableFuture<>();
          waiter = null;
        } else {
          waiter = inFlight;
        }
      }
      if (waiter != null) {
        long covered = joinUnchecked(waiter);
        synchronized (this) {
          if (covered >= generation || appliedGeneration >= generation) {
            return;
          }
        }
        continue;
      }
      long coverGeneration;
      try (ExclusiveWork.Claim claim = claimApply.get()) {
        synchronized (this) {
          coverGeneration = mutationGeneration.get();
        }
        apply.call();
      } catch (Throwable t) {
        synchronized (this) {
          inFlight.completeExceptionally(t);
          inFlight = null;
        }
        throw t;
      }
      synchronized (this) {
        appliedGeneration = Math.max(appliedGeneration, coverGeneration);
        inFlight.complete(coverGeneration);
        inFlight = null;
      }
      return;
    }
  }

  private static long joinUnchecked(CompletableFuture<Long> future) {
    try {
      return future.join();
    } catch (CompletionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException("SDN apply failed", cause);
    }
  }

  /** Extracts the executing node from a task UPID ({@code UPID:<node>:...}). */
  static String nodeFromUpid(String upid) {
    if (upid == null) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, -1, "Proxmox task UPID is missing");
    }
    String[] parts = upid.split(":", -1);
    if (parts.length < 2 || !"UPID".equals(parts[0]) || parts[1].isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR,
          -1,
          "Proxmox task UPID has an unexpected shape: " + ProxmoxApiClient.redact(upid));
    }
    return parts[1];
  }
}
