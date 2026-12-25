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
package com.yorel.muxon.scale;

import java.time.Duration;
import java.util.Map;

/**
 * Size of a scale run. The defaults are the v1 target: 100 tenants and 2,000 VMs on three nodes.
 */
record ScaleSettings(
    int tenants,
    int vms,
    int clients,
    int readSamples,
    Duration proxmoxTaskTime,
    Duration readP95Budget,
    Duration provisionTimeout) {

  static ScaleSettings from(Map<String, String> env) {
    return new ScaleSettings(
        number(env, "MUXON_SCALE_TENANTS", 100, 1),
        number(env, "MUXON_SCALE_VMS", 2000, 1),
        number(env, "MUXON_SCALE_CLIENTS", 8, 1),
        number(env, "MUXON_SCALE_READ_SAMPLES", 200, 1),
        Duration.ofMillis(number(env, "MUXON_SCALE_PVE_TASK_MS", 0, 0)),
        Duration.ofMillis(number(env, "MUXON_SCALE_READ_P95_MS", 2000, 1)),
        Duration.ofMinutes(number(env, "MUXON_SCALE_PROVISION_TIMEOUT_MIN", 90, 1)));
  }

  /** VMs the tenant at this position gets. The first tenants take what does not divide evenly. */
  int vmsOfTenant(int index) {
    return vms / tenants + (index < vms % tenants ? 1 : 0);
  }

  private static int number(Map<String, String> env, String name, int fallback, int minimum) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      return fallback;
    }
    int number = Integer.parseInt(value.trim());
    if (number < minimum) {
      throw new IllegalArgumentException(name + " must be at least " + minimum);
    }
    return number;
  }
}
