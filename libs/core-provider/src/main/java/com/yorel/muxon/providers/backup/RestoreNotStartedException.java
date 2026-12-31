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
package com.yorel.muxon.providers.backup;

/** A restore over a VM ended before the VM was changed, so its disks are what they were. */
public class RestoreNotStartedException extends RuntimeException {

  private final boolean snapshotsDeleted;

  public RestoreNotStartedException(String message, boolean snapshotsDeleted, Throwable cause) {
    super(message, cause);
    this.snapshotsDeleted = snapshotsDeleted;
  }

  /** Whether the snapshots of the VM are gone all the same. */
  public boolean snapshotsDeleted() {
    return snapshotsDeleted;
  }
}
