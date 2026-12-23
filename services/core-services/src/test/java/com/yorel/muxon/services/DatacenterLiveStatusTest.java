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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yorel.muxon.api.model.DatacenterCapacity;
import com.yorel.muxon.api.model.DatacenterHealth;
import com.yorel.muxon.api.model.DatacenterHealthStatus;
import com.yorel.muxon.api.model.DatacenterUsage;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.Resources;
import com.yorel.muxon.api.model.ResourcesCpu;
import com.yorel.muxon.api.model.ResourcesMemory;
import com.yorel.muxon.db.model.NodeEntity;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class DatacenterLiveStatusTest {

  private static final Instant NOW = Instant.parse("2026-12-23T12:00:00Z");
  private static final Instant FRESH = NOW.minusSeconds(60);
  private static final Instant STALE = NOW.minusSeconds(3600);

  private static NodeEntity node(Node.StatusEnum status, Instant lastSeenAt) {
    NodeEntity node = new NodeEntity("node");
    node.setStatus(status);
    node.setLastSeenAt(lastSeenAt);
    return node;
  }

  private static DatacenterHealth health(NodeEntity... nodes) {
    return DatacenterLiveStatus.health(List.of(nodes), NOW, Duration.ofMinutes(5));
  }

  private static DatacenterCapacity configured() {
    // Stored rows from before usage was measured carry a zero that was never a reading.
    return new DatacenterCapacity().totalCpus(1000).totalMemoryGb(8).usedCpus(0).availableCpus(1);
  }

  @Test
  void healthFollowsTheNodes() {
    NodeEntity ready = node(Node.StatusEnum.READY, FRESH);
    NodeEntity down = node(Node.StatusEnum.DOWN, STALE);
    NodeEntity maintenance = node(Node.StatusEnum.MAINTENANCE, STALE);

    assertEquals(DatacenterHealthStatus.HEALTHY, health(ready, ready).getStatus());
    assertEquals(DatacenterHealthStatus.HEALTHY, health(ready, maintenance).getStatus());
    assertEquals(DatacenterHealthStatus.DEGRADED, health(ready, down).getStatus());
    assertEquals(DatacenterHealthStatus.DOWN, health(down, maintenance).getStatus());
    assertEquals(DatacenterHealthStatus.MAINTENANCE, health(maintenance).getStatus());
    assertEquals(DatacenterHealthStatus.UNKNOWN, health().getStatus());
    assertEquals(1, health(ready, down).getReadyNodeCount());
    assertEquals(2, health(ready, down).getNodeCount());
  }

  @Test
  void readyNodeThatWasNotSeenRecentlyIsNotHealthy() {
    assertEquals(
        DatacenterHealthStatus.UNKNOWN, health(node(Node.StatusEnum.READY, STALE)).getStatus());
    assertEquals(
        DatacenterHealthStatus.UNKNOWN, health(node(Node.StatusEnum.READY, null)).getStatus());
  }

  @Test
  void usageIsMeasuredAndConfiguredTotalsStay() {
    Resources measured = new Resources().measuredAt(NOW.atOffset(ZoneOffset.UTC));
    measured.setCpu(new ResourcesCpu().total(16).available(12).usedPercent(27.5));
    measured.setMemory(new ResourcesMemory().totalMb(32768).availableMb(16384));

    DatacenterUsage usage = DatacenterLiveStatus.usage(measured);
    DatacenterCapacity capacity = DatacenterLiveStatus.capacity(configured(), usage);

    assertEquals(16, usage.getTotalCpus());
    assertEquals(4, usage.getUsedCpus());
    assertEquals(27.5, usage.getCpuUsedPercent());
    assertEquals(16, usage.getUsedMemoryGb());
    assertEquals(50.0, usage.getMemoryUsedPercent());
    assertNull(usage.getTotalStorageGb());
    assertEquals(1000, capacity.getTotalCpus());
    assertEquals(4, capacity.getUsedCpus());
    assertEquals(996, capacity.getAvailableCpus());
    assertEquals(0, capacity.getAvailableMemoryGb());
    assertNull(capacity.getUsedStorageGb());
  }

  @Test
  void nothingIsReportedAsUsedWithoutAReading() {
    assertNull(DatacenterLiveStatus.usage(null));
    DatacenterCapacity capacity = DatacenterLiveStatus.capacity(configured(), null);
    assertEquals(1000, capacity.getTotalCpus());
    assertNull(capacity.getUsedCpus());
    assertNull(capacity.getAvailableCpus());
  }
}
