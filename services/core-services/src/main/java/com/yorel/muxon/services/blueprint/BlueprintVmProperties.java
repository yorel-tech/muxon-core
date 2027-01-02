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
package com.yorel.muxon.services.blueprint;

import com.yorel.muxon.api.model.OsSpec;
import com.yorel.muxon.api.model.VmCustomizationSpec;
import java.util.List;

/** The properties a VM resource of a blueprint can have, after expressions are replaced. */
record BlueprintVmProperties(
    String type,
    Integer count,
    String name,
    String description,
    String template,
    String profile,
    Integer cpus,
    Integer memoryMb,
    String storageClass,
    List<Disk> disks,
    List<Network> networks,
    String placementGroup,
    String cpuType,
    List<Device> devices,
    Boolean moveWhileRunning,
    OsSpec os,
    VmCustomizationSpec customization,
    List<String> tags) {

  BlueprintVmProperties {
    disks = disks == null ? List.of() : disks;
    networks = networks == null ? List.of() : networks;
    devices = devices == null ? List.of() : devices;
  }

  /**
   * @param count 1 when null
   */
  record Device(String type, Integer count) {}

  record Disk(Integer sizeGb, String storageClass) {}

  /**
   * @param subnet ID, name, or VPC name and subnet name as {@code vpc/subnet}
   * @param securityGroups IDs or names, in the VPC of the subnet
   */
  record Network(String subnet, List<String> securityGroups) {

    Network {
      securityGroups = securityGroups == null ? List.of() : securityGroups;
    }
  }
}
