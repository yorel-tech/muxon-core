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
package com.yorel.muxon.providers.network;

import java.util.UUID;

/**
 * Runs provider reconciliation for startup, periodic, post-inventory, and on-demand triggers.
 * The provider lock is held for the whole body so two triggers cannot reconcile one provider
 * together.
 */
public final class NetworkReconcileScheduler {

  public enum Trigger {
    STARTUP,
    PERIODIC,
    POST_INVENTORY,
    ON_DEMAND
  }

  private final NetworkReconcileLock lock;

  public NetworkReconcileScheduler() {
    this(new NetworkReconcileLock());
  }

  public NetworkReconcileScheduler(NetworkReconcileLock lock) {
    this.lock = lock;
  }

  /** Returns false when this provider is already reconciling. The body is not called. */
  public boolean run(UUID providerId, Trigger trigger, Runnable body) {
    if (trigger == null || body == null) {
      throw new IllegalArgumentException("trigger and body are required");
    }
    if (!lock.tryAcquire(providerId)) {
      return false;
    }
    try {
      body.run();
      return true;
    } finally {
      lock.release(providerId);
    }
  }
}
