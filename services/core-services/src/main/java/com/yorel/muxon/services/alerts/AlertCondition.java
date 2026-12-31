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

import java.util.UUID;

/** Something that is wrong right now. */
public record AlertCondition(
    AlertRule rule,
    AlertSeverity severity,
    String resourceType,
    UUID resourceId,
    String resourceName,
    String message,
    String key) {

  public static AlertCondition of(
      AlertRule rule,
      AlertSeverity severity,
      String resourceType,
      UUID resourceId,
      String resourceName,
      String message) {
    return new AlertCondition(
        rule, severity, resourceType, resourceId, resourceName, message, rule + ":" + resourceId);
  }
}
