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
package com.yorel.muxon.db.placement;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A VM that needs a node.
 *
 * @param group null when it is in none
 * @param cpuType null when it asks for none
 * @param storages that its disks and image need
 */
public record PlacementRequest(
    UUID vmId,
    String name,
    long memoryMb,
    int cpus,
    VmTraits traits,
    GroupRule group,
    CpuNeed cpuType,
    List<DeviceNeed> devices,
    Set<String> storages,
    UUID grantId,
    Guarantee guarantee) {

  public PlacementRequest(
      UUID vmId,
      String name,
      long memoryMb,
      int cpus,
      VmTraits traits,
      GroupRule group,
      CpuNeed cpuType,
      List<DeviceNeed> devices,
      Set<String> storages) {
    this(
        vmId,
        name,
        memoryMb,
        cpus,
        traits,
        group,
        cpuType,
        devices,
        storages,
        null,
        Guarantee.NONE);
  }

  /** The same VM with another size. */
  public PlacementRequest withSize(long newMemoryMb, int newCpus, Guarantee newGuarantee) {
    return new PlacementRequest(
        vmId,
        name,
        newMemoryMb,
        newCpus,
        traits,
        group,
        cpuType,
        devices,
        storages,
        grantId,
        newGuarantee);
  }
}
