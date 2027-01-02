/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.plugins;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Stops calls after several failures in a row. When the pause is over, one call goes through, and
 * its result decides for the others.
 */
final class CircuitBreaker {

  private final int threshold;
  private final long pauseNanos;
  private final LongSupplier clock;

  private int failures;
  private boolean open;
  private long openedAt;

  CircuitBreaker(int threshold, Duration pause, LongSupplier clock) {
    this.threshold = threshold;
    this.pauseNanos = pause.toNanos();
    this.clock = clock;
  }

  /** Whether a call may go out now. */
  synchronized boolean allows() {
    if (!open) {
      return true;
    }
    if (clock.getAsLong() - openedAt < pauseNanos) {
      return false;
    }
    // The next callers wait for the result of this one, or for another pause.
    openedAt = clock.getAsLong();
    return true;
  }

  synchronized void succeeded() {
    failures = 0;
    open = false;
  }

  synchronized void failed() {
    failures++;
    if (failures >= threshold) {
      open = true;
      openedAt = clock.getAsLong();
    }
  }
}
