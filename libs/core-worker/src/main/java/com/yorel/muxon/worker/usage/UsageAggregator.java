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
package com.yorel.muxon.worker.usage;

import com.yorel.muxon.api.model.Resources;
import com.yorel.muxon.api.model.ResourcesCpu;
import com.yorel.muxon.api.model.ResourcesMemory;
import com.yorel.muxon.api.model.ResourcesStorage;
import com.yorel.muxon.providers.usage.NodeUsage;
import com.yorel.muxon.providers.usage.StorageUsage;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Sums node readings into the {@code resources} stored on their node cluster. */
final class UsageAggregator {

  private static final long MIB = 1024L * 1024L;
  private static final long GIB = 1024L * MIB;

  private UsageAggregator() {}

  /**
   * @return the summed resources of the online nodes, or null when none is online
   */
  static Resources sum(Collection<NodeUsage> nodes, Instant measuredAt) {
    int cpuTotal = 0;
    double cpuUsed = 0;
    long memoryTotal = 0;
    long memoryUsed = 0;
    long storageTotal = 0;
    long storageUsed = 0;
    boolean anyOnline = false;
    Set<String> sharedPools = new HashSet<>();
    for (NodeUsage node : nodes) {
      if (!node.online()) {
        continue;
      }
      anyOnline = true;
      cpuTotal += node.cpuTotal();
      cpuUsed += node.cpuUsed();
      memoryTotal += node.memoryTotalBytes();
      memoryUsed += node.memoryUsedBytes();
      for (StorageUsage pool : node.storage()) {
        if (pool.shared() && !sharedPools.add(pool.key())) {
          continue;
        }
        storageTotal += pool.totalBytes();
        storageUsed += pool.usedBytes();
      }
    }
    if (!anyOnline) {
      return null;
    }

    Resources resources = new Resources();
    resources.setMeasuredAt(measuredAt.atOffset(ZoneOffset.UTC));
    if (cpuTotal > 0) {
      ResourcesCpu cpu = new ResourcesCpu();
      cpu.setTotal(cpuTotal);
      cpu.setAvailable((int) Math.max(0, Math.round(cpuTotal - cpuUsed)));
      cpu.setUsedPercent(Math.round(1000.0 * cpuUsed / cpuTotal) / 10.0);
      resources.setCpu(cpu);
    }
    if (memoryTotal > 0) {
      ResourcesMemory memory = new ResourcesMemory();
      memory.setTotalMb((int) (memoryTotal / MIB));
      memory.setAvailableMb((int) (Math.max(0, memoryTotal - memoryUsed) / MIB));
      resources.setMemory(memory);
    }
    if (storageTotal > 0) {
      ResourcesStorage storage = new ResourcesStorage();
      storage.setTotalGb((int) (storageTotal / GIB));
      storage.setAvailableGb((int) (Math.max(0, storageTotal - storageUsed) / GIB));
      resources.setStorage(storage);
    }
    return resources;
  }
}
