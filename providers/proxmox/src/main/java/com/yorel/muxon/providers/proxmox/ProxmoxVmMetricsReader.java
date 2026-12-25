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

import com.yorel.muxon.providers.usage.VmUsageSample;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Reads the usage history Proxmox records for a VM ({@code rrddata}). */
public final class ProxmoxVmMetricsReader {

  /** A person is waiting for the answer. */
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final ProxmoxApiClient client;

  public ProxmoxVmMetricsReader(ProxmoxApiClient client) {
    this.client = client;
  }

  public static ProxmoxVmMetricsReader connect(String endpoint, Map<String, String> credentials) {
    return new ProxmoxVmMetricsReader(
        new ProxmoxApiClient(endpoint, ProxmoxUsageReader.withRealm(credentials), TIMEOUT));
  }

  /**
   * @param timeframe {@code hour}, {@code day} or {@code week}
   * @return samples in time order; empty when the cluster has no VM with this id
   */
  public List<VmUsageSample> read(int vmid, String timeframe) {
    String node = null;
    for (JsonNode row : client.get("/cluster/resources?type=vm")) {
      if ("qemu".equals(row.path("type").asString("")) && row.path("vmid").asInt(-1) == vmid) {
        node = row.path("node").asString("");
      }
    }
    if (node == null) {
      return List.of();
    }
    JsonNode rows =
        client.get(
            "/nodes/"
                + ProxmoxApiClient.encodeSegment(node)
                + "/qemu/"
                + vmid
                + "/rrddata?cf=AVERAGE&timeframe="
                + timeframe);
    List<VmUsageSample> samples = new ArrayList<>();
    for (JsonNode row : rows) {
      Double cpu = number(row, "cpu");
      Double memory = number(row, "mem");
      Double memoryTotal = number(row, "maxmem");
      samples.add(
          new VmUsageSample(
              Instant.ofEpochSecond(row.path("time").asLong()),
              cpu == null ? null : Math.round(cpu * 1000.0) / 10.0,
              memory == null ? null : Math.round(memory),
              memoryTotal == null ? null : Math.round(memoryTotal),
              number(row, "netin"),
              number(row, "netout"),
              number(row, "diskread"),
              number(row, "diskwrite")));
    }
    samples.sort((a, b) -> a.time().compareTo(b.time()));
    return samples;
  }

  private static Double number(JsonNode row, String field) {
    JsonNode value = row.path(field);
    return value.isNumber() ? value.asDouble() : null;
  }
}
