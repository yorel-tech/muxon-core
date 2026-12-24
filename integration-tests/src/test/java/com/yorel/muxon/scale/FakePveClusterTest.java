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
package com.yorel.muxon.scale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.providers.proxmox.ProxmoxApiClient;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Talks to the fake cluster with the client Muxon uses for a real one. */
class FakePveClusterTest {

  private static ProxmoxApiClient client(FakePveCluster cluster, String fingerprint) {
    return new ProxmoxApiClient(
        "https://localhost:" + cluster.port(),
        Map.of("username", "root@pam", "password", "secret", "tlsFingerprint", fingerprint));
  }

  @Test
  void aVmIsCreatedStartedAndDeleted() {
    try (FakePveCluster cluster = new FakePveCluster(Duration.ZERO)) {
      ProxmoxApiClient pve = client(cluster, cluster.fingerprint());
      String vmid = pve.get("/cluster/nextid").asString("");

      String upid = pve.postForm("/nodes/pve2/qemu", Map.of("vmid", vmid)).asString("");
      assertEquals(
          "OK", pve.get("/nodes/pve2/tasks/" + upid + "/status").path("exitstatus").asString(""));
      pve.postForm("/nodes/pve2/qemu/" + vmid + "/status/start", Map.of());

      assertEquals(1, cluster.runningVms());
      assertEquals(Map.of("pve1", 0L, "pve2", 1L, "pve3", 0L), cluster.vmsPerNode());
      pve.delete("/nodes/pve2/qemu/" + vmid);
      assertEquals(0, cluster.runningVms());
      assertEquals(Set.of(), cluster.unknownRequests());
    }
  }

  @Test
  void aRequestItCannotAnswerIsRecorded() {
    try (FakePveCluster cluster = new FakePveCluster(Duration.ZERO)) {
      ProxmoxApiClient pve = client(cluster, cluster.fingerprint());

      assertThrows(ProxmoxApiException.class, () -> pve.get("/cluster/ha/groups"));
      assertEquals(Set.of("GET /cluster/ha/groups"), cluster.unknownRequests());
    }
  }

  @Test
  void anotherCertificateFingerprintIsRefused() {
    try (FakePveCluster cluster = new FakePveCluster(Duration.ZERO)) {
      ProxmoxApiClient pve = client(cluster, "00:".repeat(31) + "00");

      assertThrows(ProxmoxApiException.class, () -> pve.get("/nodes"));
    }
  }
}
