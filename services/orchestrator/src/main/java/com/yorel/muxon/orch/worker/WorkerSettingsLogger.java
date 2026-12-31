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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Tells the operator at startup about worker settings that are easy to get wrong. */
@Component
public class WorkerSettingsLogger {

  private static final Logger log = LoggerFactory.getLogger(WorkerSettingsLogger.class);

  public WorkerSettingsLogger(Environment environment) {
    if (environment.containsProperty("muxon.enterprise.enabled")) {
      log.warn(
          "muxon.enterprise.enabled is no longer used and can be removed. To stop this instance"
              + " from carrying out commands, set muxon.worker.enabled=false");
    }
    if (environment.containsProperty("muxon.worker.stall-threshold-minutes")) {
      log.warn(
          "muxon.worker.stall-threshold-minutes is no longer used and can be removed. The work of"
              + " a dead worker is taken over after muxon.worker.claim-timeout-seconds");
    }
    if (!environment.getProperty("muxon.worker.enabled", Boolean.class, true)) {
      log.warn(
          "muxon.worker.enabled=false: this instance does not carry out commands. VM work waits"
              + " until another orchestrator instance picks it up");
    }
  }
}
