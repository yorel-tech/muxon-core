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
 * @param cpuSockets physical CPU sockets, or 0 when the reading does not say
 * @param cpuUsed CPUs in use, fractional
 */
public record NodeUsage(
    boolean online,
    int cpuTotal,
    int cpuSockets,
    double cpuUsed,
    long memoryTotalBytes,
    long memoryUsedBytes,
    List<StorageUsage> storage) {

  public NodeUsage {
    storage = storage == null ? List.of() : List.copyOf(storage);
  }

  public static NodeUsage offline() {
    return new NodeUsage(false, 0, 0, 0, 0, 0, List.of());
  }

  public NodeUsage withCpuSockets(int sockets) {
    return new NodeUsage(
        online, cpuTotal, sockets, cpuUsed, memoryTotalBytes, memoryUsedBytes, storage);
  }
}
