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
package com.yorel.muxon.spi.queue;

/** Queue command types for VM-scoped work ({@code EntityType.VM}). */
public final class VmQueueCommands {

  private VmQueueCommands() {}

  /**
   * Resolve provider console connection details for a running VM. Produced by core-services;
   * orchestrator fills {@code payload} result fields and marks the row completed.
   */
  public static final String CONSOLE_RESOLVE = "VM_CONSOLE_RESOLVE_COMMAND";

  public static final String BACKUP = "VM_BACKUP_COMMAND";
  public static final String BACKUP_DELETE = "VM_BACKUP_DELETE_COMMAND";
  public static final String RESTORE = "VM_RESTORE_COMMAND";

  /** Moves a VM to another node, as the row in {@code vm_moves} says. */
  public static final String MOVE = "VM_MOVE_COMMAND";

  /** Whether the command can copy whole disks for hours. */
  public static boolean isLongTransfer(String queueType) {
    return BACKUP.equals(queueType) || RESTORE.equals(queueType) || MOVE.equals(queueType);
  }

  public static final String RESIZE = "VM_RESIZE_COMMAND";
  public static final String SNAPSHOT_CREATE = "VM_SNAPSHOT_CREATE_COMMAND";
  public static final String SNAPSHOT_DELETE = "VM_SNAPSHOT_DELETE_COMMAND";
  public static final String SNAPSHOT_REVERT = "VM_SNAPSHOT_REVERT_COMMAND";
}
