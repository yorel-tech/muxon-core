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

/** The built-in rules. */
public enum AlertRule {
  PROVIDER_ERROR,
  PROVIDER_UNREACHABLE,
  NODE_DOWN,
  CLUSTER_MEMORY_HIGH,
  CLUSTER_STORAGE_HIGH,
  VM_ERROR,
  JOB_FAILED,
  BACKUP_OVERDUE,
  BACKUP_TARGET_UNAVAILABLE,
  BACKUP_JOB_CHANGED,
  REDUNDANCY_LOST,
  GUARANTEES_NOT_COVERED,
  PLUGIN_DOWN,
  PLUGIN_CERTIFICATE_ENDS
}
