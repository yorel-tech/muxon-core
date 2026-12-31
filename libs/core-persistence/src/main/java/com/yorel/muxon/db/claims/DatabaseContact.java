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
package com.yorel.muxon.db.claims;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * How long this process has reached the database without interruption. After an outage of the
 * database every claim has ended, although the workers behind them are alive. They need a moment to
 * renew before anyone may take their work away.
 */
public final class DatabaseContact {

  private final long longestGap;
  private final LongSupplier nanoTime;
  private long since;
  private long last;
  private boolean inContact;

  /**
   * @param longestGap how far apart two contacts may be to count as uninterrupted
   */
  public DatabaseContact(Duration longestGap, LongSupplier nanoTime) {
    this.longestGap = longestGap.toNanos();
    this.nanoTime = nanoTime;
  }

  public synchronized void reached() {
    long now = nanoTime.getAsLong();
    if (!inContact || now - last > longestGap) {
      since = now;
    }
    last = now;
    inContact = true;
  }

  public synchronized void lost() {
    inContact = false;
  }

  /** Whether the contact has lasted for at least this long. */
  public synchronized boolean hasLasted(Duration duration) {
    return inContact && nanoTime.getAsLong() - since >= duration.toNanos();
  }
}
