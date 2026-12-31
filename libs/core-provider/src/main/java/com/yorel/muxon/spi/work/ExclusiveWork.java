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
package com.yorel.muxon.spi.work;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Lets one holder at a time do a piece of work, by the name of the work. */
public interface ExclusiveWork {

  /** Claims the work, or returns nothing while another holder does it. Never waits. */
  Optional<Claim> tryClaim(String name);

  /**
   * Waits until the work is free.
   *
   * @throws IllegalStateException when it is not free within {@code maxWait}
   */
  default Claim claim(String name, Duration maxWait) {
    long deadline = System.nanoTime() + maxWait.toNanos();
    while (true) {
      Optional<Claim> claim = tryClaim(name);
      if (claim.isPresent()) {
        return claim.get();
      }
      if (System.nanoTime() - deadline >= 0) {
        throw new IllegalStateException(
            "'" + name + "' was not free within " + maxWait.toSeconds() + " seconds");
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting for '" + name + "'", e);
      }
    }
  }

  /** Does the work unless another holder does it. Returns whether it was done. */
  default boolean runIfFree(String name, Runnable work) {
    Optional<Claim> claim = tryClaim(name);
    if (claim.isEmpty()) {
      return false;
    }
    try (Claim held = claim.get()) {
      work.run();
      return true;
    }
  }

  /** The right to do the work, until it is closed. */
  interface Claim extends AutoCloseable {

    /** False once another holder may have taken over, for example after a long outage. */
    boolean held();

    @Override
    void close();
  }

  /** Holders within this process only. */
  static ExclusiveWork withinProcess() {
    Set<String> names = ConcurrentHashMap.newKeySet();
    return name -> {
      if (!names.add(name)) {
        return Optional.empty();
      }
      AtomicBoolean open = new AtomicBoolean(true);
      return Optional.of(
          new Claim() {
            @Override
            public boolean held() {
              return open.get();
            }

            @Override
            public void close() {
              if (open.compareAndSet(true, false)) {
                names.remove(name);
              }
            }
          });
    };
  }
}
