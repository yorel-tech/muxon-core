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

import com.yorel.muxon.providers.UsbSource;
import java.util.List;
import java.util.UUID;

/**
 * A VM that has a node, also when it is still being built or stopped.
 *
 * @param devices one entry for each device
 * @param grantId the access of its tenant to the datacenter; null when nothing is guaranteed
 */
public record PlacedVm(
    UUID id,
    UUID nodeId,
    long memoryMb,
    int cpus,
    UUID groupId,
    List<HeldDevice> devices,
    UUID grantId,
    Guarantee guarantee) {

  public PlacedVm(
      UUID id, UUID nodeId, long memoryMb, int cpus, UUID groupId, List<HeldDevice> devices) {
    this(id, nodeId, memoryMb, cpus, groupId, devices, null, Guarantee.NONE);
  }

  /** Whether the hypervisor takes all its memory when it starts. */
  public boolean locksMemory() {
    return devices.stream().anyMatch(device -> !UsbSource.isUsb(device.source()));
  }

  /**
   * @param address null where the hypervisor picks the device
   */
  public record HeldDevice(UUID typeId, String source, String address) {}
}
