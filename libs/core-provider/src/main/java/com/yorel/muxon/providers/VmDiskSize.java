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
package com.yorel.muxon.providers;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Disk sizes requested in the {@code storage} part of a VM's spec. */
public final class VmDiskSize {

  /** Most disks a VM can have: Proxmox numbers them scsi0 to scsi30. */
  public static final int MAX_DISKS = 31;

  private VmDiskSize() {}

  /**
   * Sizes of the VM's disks, in the order the guest sees them. A VM always has at least one disk.
   *
   * @param specJson the VM spec as stored on the VM; may be null or blank
   * @param defaultMb used for a disk without a size, and for the only disk when none is listed
   * @throws IllegalArgumentException if the spec is not JSON or lists more than {@link #MAX_DISKS}
   *     disks
   */
  public static List<Long> diskSizesMb(String specJson, long defaultMb) {
    JsonNode disks = VmComputeSize.readSpec(specJson).path("storage").path("disks");
    if (disks.size() > MAX_DISKS) {
      throw new IllegalArgumentException("A VM can have at most " + MAX_DISKS + " disks");
    }
    List<Long> sizes = new ArrayList<>();
    for (JsonNode disk : disks) {
      long sizeMb = disk.path("sizeMb").asLong(0);
      sizes.add(sizeMb > 0 ? sizeMb : defaultMb);
    }
    return sizes.isEmpty() ? List.of(defaultMb) : List.copyOf(sizes);
  }
}
