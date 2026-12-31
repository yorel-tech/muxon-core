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
package com.yorel.muxon.services.backup;

import java.time.Instant;
import java.util.UUID;

/**
 * A backup that Muxon was asked to make or delete is done. Published as a Spring application event
 * in the transaction that records the outcome, so a listener that writes takes part in it.
 *
 * @param volume null when a deletion or a failure is reported
 * @param error why it failed, or null
 */
public record VmBackupEvent(
    Kind kind,
    UUID vmId,
    UUID backupId,
    String volume,
    Long sizeBytes,
    Instant madeAt,
    String error) {

  public enum Kind {
    MADE,
    DELETED
  }
}
