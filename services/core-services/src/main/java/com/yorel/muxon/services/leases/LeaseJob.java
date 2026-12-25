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
package com.yorel.muxon.services.leases;

import java.time.Duration;
import java.time.Instant;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Acts on leases once a minute, in one copy of Core at a time. */
@Component
public class LeaseJob {

  /** Shorter than the interval, so that the next run is never refused by the last one. */
  private static final Duration CLAIM = Duration.ofSeconds(50);

  private final LeaseStore store;
  private final LeaseEnforcer enforcer;
  private final LeaseNotifier notifier;

  public LeaseJob(LeaseStore store, LeaseEnforcer enforcer, LeaseNotifier notifier) {
    this.store = store;
    this.enforcer = enforcer;
    this.notifier = notifier;
  }

  @Scheduled(
      initialDelayString = "${muxon.leases.initial-delay-ms:45000}",
      fixedDelayString = "${muxon.leases.interval-ms:60000}")
  public void run() {
    Instant now = Instant.now();
    if (!store.claimRun(now, now.plus(CLAIM))) {
      return;
    }
    enforcer.run(now);
    notifier.sendDue(now);
  }
}
