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
package com.yorel.muxon.services.alerts;

import com.yorel.muxon.db.claims.SingleCopy;
import java.time.Instant;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Checks the rules and sends what is due, once a minute. */
@Component
public class AlertEvaluationJob {

  private final AlertConditions conditions;
  private final AlertService alerts;
  private final AlertNotifier notifier;

  public AlertEvaluationJob(
      AlertConditions conditions, AlertService alerts, AlertNotifier notifier) {
    this.conditions = conditions;
    this.alerts = alerts;
    this.notifier = notifier;
  }

  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.alerts.initial-delay-ms:30000}",
      fixedDelayString = "${muxon.alerts.interval-ms:60000}")
  public void evaluate() {
    Instant now = Instant.now();
    alerts.reconcile(conditions.current(now), now);
  }

  /** Apart from the check, so that a receiver that hangs does not delay it. */
  @SingleCopy
  @Scheduled(
      initialDelayString = "${muxon.alerts.initial-delay-ms:30000}",
      fixedDelayString = "${muxon.alerts.interval-ms:60000}")
  public void send() {
    notifier.sendPending();
  }
}
