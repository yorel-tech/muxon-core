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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.usage.VmUsageSample;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmMetricsReaderTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxVmMetricsReader reader() {
    return ProxmoxVmMetricsReader.connect(server.baseUrl(), Map.of("apiToken", "t"));
  }

  @Test
  void readsTheHistoryFromTheNodeThatHoldsTheVm() {
    server.enqueueGet(
        "/api2/json/cluster/resources",
        """
        [{"type":"qemu","node":"pve1","vmid":99},{"type":"qemu","node":"pve2","vmid":100}]
        """);
    server.enqueueGet(
        "/api2/json/nodes/pve2/qemu/100/rrddata",
        """
        [{"time":120,"cpu":0.1234,"mem":1024.6,"maxmem":4096,"netin":10.5,"netout":20,
          "diskread":0,"diskwrite":5},
         {"time":60}]
        """);

    List<VmUsageSample> samples = reader().read(100, "hour");

    assertEquals(2, samples.size());
    assertEquals(Instant.ofEpochSecond(60), samples.get(0).time());
    assertNull(samples.get(0).cpuPercent());
    assertNull(samples.get(0).memoryUsedBytes());
    VmUsageSample latest = samples.get(1);
    assertEquals(12.3, latest.cpuPercent());
    assertEquals(1025L, latest.memoryUsedBytes());
    assertEquals(4096L, latest.memoryTotalBytes());
    assertEquals(10.5, latest.networkInBytesPerSecond());
    assertEquals(20.0, latest.networkOutBytesPerSecond());
    assertEquals(0.0, latest.diskReadBytesPerSecond());
    assertEquals(5.0, latest.diskWriteBytesPerSecond());
  }

  @Test
  void aVmTheClusterDoesNotHaveHasNoSamples() {
    server.enqueueGet("/api2/json/cluster/resources", "[]");
    assertTrue(reader().read(100, "day").isEmpty());
  }

  @Test
  void anErrorFromProxmoxIsNotAnEmptyHistory() {
    server.enqueue("GET", "/api2/json/cluster/resources", 500, "{}");
    assertThrows(ProxmoxApiException.class, () -> reader().read(100, "hour"));
  }
}
