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
package com.yorel.muxon.services;

import com.yorel.muxon.api.model.DatacenterCapacity;
import com.yorel.muxon.api.model.DatacenterHealth;
import com.yorel.muxon.api.model.DatacenterHealthStatus;
import com.yorel.muxon.api.model.DatacenterUsage;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.Resources;
import com.yorel.muxon.db.model.NodeEntity;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;

/** Derives datacenter usage and health from what was last read from its node cluster. */
final class DatacenterLiveStatus {

  private DatacenterLiveStatus() {}

  /**
   * @return usage from the cluster reading, or null when there is none
   */
  static DatacenterUsage usage(Resources measured) {
    if (measured == null || measured.getMeasuredAt() == null) {
      return null;
    }
    DatacenterUsage usage = new DatacenterUsage();
    usage.setMeasuredAt(measured.getMeasuredAt());
    if (measured.getCpu() != null) {
      int total = measured.getCpu().getTotal();
      usage.setTotalCpus(total);
      usage.setUsedCpus(total - measured.getCpu().getAvailable());
      usage.setCpuUsedPercent(measured.getCpu().getUsedPercent());
    }
    if (measured.getMemory() != null) {
      int total = measured.getMemory().getTotalMb();
      int used = total - measured.getMemory().getAvailableMb();
      usage.setTotalMemoryGb(Math.round(total / 1024f));
      usage.setUsedMemoryGb(Math.round(used / 1024f));
      usage.setMemoryUsedPercent(percent(used, total));
    }
    if (measured.getStorage() != null) {
      int total = measured.getStorage().getTotalGb();
      int used = total - measured.getStorage().getAvailableGb();
      usage.setTotalStorageGb(total);
      usage.setUsedStorageGb(used);
      usage.setStorageUsedPercent(percent(used, total));
    }
    return usage;
  }

  /** The configured totals, with used and available filled in from {@code usage} when known. */
  static DatacenterCapacity capacity(DatacenterCapacity configured, DatacenterUsage usage) {
    if (configured == null) {
      return null;
    }
    DatacenterCapacity capacity = new DatacenterCapacity();
    capacity.setTotalCpus(configured.getTotalCpus());
    capacity.setTotalMemoryGb(configured.getTotalMemoryGb());
    capacity.setTotalStorageGb(configured.getTotalStorageGb());
    if (usage != null) {
      capacity.setUsedCpus(usage.getUsedCpus());
      capacity.setAvailableCpus(available(configured.getTotalCpus(), usage.getUsedCpus()));
      capacity.setUsedMemoryGb(usage.getUsedMemoryGb());
      capacity.setAvailableMemoryGb(
          available(configured.getTotalMemoryGb(), usage.getUsedMemoryGb()));
      capacity.setUsedStorageGb(usage.getUsedStorageGb());
      capacity.setAvailableStorageGb(
          available(configured.getTotalStorageGb(), usage.getUsedStorageGb()));
    }
    return capacity;
  }

  /** A node counts as ready only if it was seen online within {@code staleAfter}. */
  static DatacenterHealth health(Collection<NodeEntity> nodes, Instant now, Duration staleAfter) {
    int ready = 0;
    int down = 0;
    int maintenance = 0;
    for (NodeEntity node : nodes) {
      if (node.getStatus() == Node.StatusEnum.MAINTENANCE) {
        maintenance++;
      } else if (node.getStatus() == Node.StatusEnum.DOWN) {
        down++;
      } else if (node.getStatus() == Node.StatusEnum.READY
          && node.getLastSeenAt() != null
          && node.getLastSeenAt().isAfter(now.minus(staleAfter))) {
        ready++;
      }
    }
    int expected = nodes.size() - maintenance;

    DatacenterHealth health = new DatacenterHealth();
    health.setNodeCount(nodes.size());
    health.setReadyNodeCount(ready);
    nodes.stream()
        .map(NodeEntity::getLastSeenAt)
        .filter(Objects::nonNull)
        .max(Comparator.naturalOrder())
        .ifPresent(seen -> health.setLastSeenAt(seen.atOffset(ZoneOffset.UTC)));
    if (nodes.isEmpty()) {
      health.setStatus(DatacenterHealthStatus.UNKNOWN);
    } else if (expected == 0) {
      health.setStatus(DatacenterHealthStatus.MAINTENANCE);
    } else if (ready == expected) {
      health.setStatus(DatacenterHealthStatus.HEALTHY);
    } else if (ready > 0) {
      health.setStatus(DatacenterHealthStatus.DEGRADED);
    } else if (down == expected) {
      health.setStatus(DatacenterHealthStatus.DOWN);
    } else {
      health.setStatus(DatacenterHealthStatus.UNKNOWN);
    }
    return health;
  }

  private static Integer available(Integer total, Integer used) {
    return total == null || used == null ? null : Math.max(0, total - used);
  }

  private static Double percent(int used, int total) {
    return total > 0 ? Math.round(1000.0 * used / total) / 10.0 : null;
  }
}
