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
package com.yorel.muxon.providers.usage;

import java.util.List;

/**
 * One reading of a hypervisor node. The measurements are meaningful only when {@code online}.
 *
 * @param cpuUsed CPUs in use, fractional
 * @param storageNames the storages that the node can use, or null when the reading does not say
 * @param guests every VM and container on the node, or null when the reading does not say
 * @param hardware null when it was not read this time
 * @param devices what can be passed through, or null when it was not read this time
 */
public record NodeUsage(
    boolean online,
    int cpuTotal,
    double cpuUsed,
    long memoryTotalBytes,
    long memoryUsedBytes,
    List<StorageUsage> storage,
    List<String> storageNames,
    List<Guest> guests,
    NodeHardware hardware,
    List<NodeDevices> devices) {

  public NodeUsage {
    storage = storage == null ? List.of() : List.copyOf(storage);
  }

  public static NodeUsage offline() {
    return new NodeUsage(false, 0, 0, 0, 0, List.of(), null, null, null, null);
  }

  public NodeUsage withHardware(NodeHardware read) {
    return new NodeUsage(
        online,
        cpuTotal,
        cpuUsed,
        memoryTotalBytes,
        memoryUsedBytes,
        storage,
        storageNames,
        guests,
        read,
        devices);
  }

  public NodeUsage withDevices(List<NodeDevices> read) {
    return new NodeUsage(
        online,
        cpuTotal,
        cpuUsed,
        memoryTotalBytes,
        memoryUsedBytes,
        storage,
        storageNames,
        guests,
        hardware,
        read);
  }

  public NodeUsage withGuests(List<Guest> read) {
    return new NodeUsage(
        online,
        cpuTotal,
        cpuUsed,
        memoryTotalBytes,
        memoryUsedBytes,
        storage,
        storageNames,
        read,
        hardware,
        devices);
  }
}
