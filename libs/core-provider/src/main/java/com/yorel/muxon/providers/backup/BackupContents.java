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

import java.util.List;

/**
 * What a VM was when it was backed up.
 *
 * @param disks the disks that are in the backup, the boot disk first
 * @param excludedDisks how many disks of the VM are not in the backup
 * @param osType {@code linux}, {@code windows}, or null when it is not known
 * @param guestIdentity the identity that the hypervisor had given the VM, or null
 */
public record BackupContents(
    String name,
    int cpus,
    int memoryMb,
    List<Disk> disks,
    int excludedDisks,
    String osType,
    String guestIdentity) {

  /**
   * @param slot the slot of the disk in Muxon
   * @param fixed whether Muxon cannot change the disk in this slot
   */
  public record Disk(int slot, int sizeMb, boolean fixed) {}
}
