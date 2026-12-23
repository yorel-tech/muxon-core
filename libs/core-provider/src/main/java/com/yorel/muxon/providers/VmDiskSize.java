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

/** Disk sizes requested in the {@code storage} part of a VM's spec. */
public final class VmDiskSize {

  private VmDiskSize() {}

  /**
   * Size of the VM's first disk, the only one the providers create.
   *
   * @param specJson the VM spec as stored on the VM; may be null or blank
   * @param defaultMb returned when the spec has no size for that disk
   * @throws IllegalArgumentException if the spec is not JSON
   */
  public static long firstDiskMb(String specJson, long defaultMb) {
    long sizeMb =
        VmComputeSize.readSpec(specJson)
            .path("storage")
            .path("disks")
            .path(0)
            .path("sizeMb")
            .asLong(0);
    return sizeMb > 0 ? sizeMb : defaultMb;
  }
}
