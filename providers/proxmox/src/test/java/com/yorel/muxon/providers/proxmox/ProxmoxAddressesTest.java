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

import com.yorel.muxon.common.tls.HypervisorTls;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProxmoxAddressesTest {

  private final MockPveServer second = new MockPveServer();
  private String down;

  @BeforeEach
  void findAnAddressWhereNothingListens() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      down = "http://127.0.0.1:" + socket.getLocalPort();
    }
  }

  @AfterEach
  void stop() {
    second.close();
  }

  private static Map<String, String> with(String... more) {
    StringBuilder list = new StringBuilder("[");
    for (String endpoint : more) {
      list.append(list.length() > 1 ? "," : "").append("{\"endpoint\":\"" + endpoint + "\"}");
    }
    Map<String, String> credentials = new HashMap<>(Map.of("apiToken", "t"));
    credentials.put(ProxmoxAddresses.ADDITIONAL_KEY, list + "]");
    return credentials;
  }

  @Test
  void theNextAddressIsUsedWhenTheFirstIsDownAndStaysInUse() {
    second.enqueueGet("/api2/json/version", "{}");
    Map<String, String> credentials = with(second.baseUrl());

    new ProxmoxApiClient(down, credentials).get("/version");

    assertEquals(1, second.countRequests("GET", "/api2/json/version"));
    assertEquals(second.baseUrl(), ProxmoxAddresses.of(down, credentials).current().endpoint());
  }

  @Test
  void aChangeIsSentOnceWhenItMayHaveArrived() {
    try (MockPveServer first = new MockPveServer()) {
      first.enqueueDelayed("POST", "/api2/json/x", 200, "{\"data\":null}", 2000);
      var client =
          new ProxmoxApiClient(first.baseUrl(), with(second.baseUrl()), Duration.ofMillis(200));

      assertThrows(ProxmoxApiException.class, () -> client.postForm("/x", Map.of()));

      assertEquals(0, second.requests().size());
    }
  }

  @Test
  void anErrorAnswerIsNotAReasonToChange() {
    try (MockPveServer first = new MockPveServer()) {
      first.enqueue("GET", "/api2/json/x", 500, "{}");
      var client = new ProxmoxApiClient(first.baseUrl(), with(second.baseUrl()));

      assertThrows(ProxmoxApiException.class, () -> client.get("/x"));

      assertEquals(0, second.requests().size());
    }
  }

  @Test
  void theFailureShowsWhenNoAddressWorks() {
    var client = new ProxmoxApiClient(down, with(down + "/"));

    var failure = assertThrows(ProxmoxApiException.class, () -> client.get("/x"));

    assertEquals(ProxmoxApiException.Kind.NETWORK, failure.kind());
  }

  @Test
  void aFingerprintBelongsToOneAddress() {
    var credentials = new HashMap<>(Map.of("apiToken", "t"));
    credentials.put(HypervisorTls.FINGERPRINT_KEY, "AA");
    credentials.put(
        ProxmoxAddresses.ADDITIONAL_KEY,
        "[{\"endpoint\":\"https://b\"},{\"endpoint\":\"https://c:1\",\"tlsFingerprint\":\"CC\"}]");

    var all = ProxmoxAddresses.of("https://a:8006", credentials).inOrder();

    assertEquals("AA", all.get(0).credentials().get(HypervisorTls.FINGERPRINT_KEY));
    assertEquals("https://b:8006", all.get(1).endpoint());
    assertNull(all.get(1).credentials().get(HypervisorTls.FINGERPRINT_KEY));
    assertEquals("CC", all.get(2).credentials().get(HypervisorTls.FINGERPRINT_KEY));
  }

  private static final String CLUSTER =
      "[{\"type\":\"cluster\",\"name\":\"c\"},"
          + "{\"type\":\"node\",\"name\":\"pve1\",\"ip\":\"10.0.0.1\",\"local\":%d},"
          + "{\"type\":\"node\",\"name\":\"pve2\",\"ip\":\"%s\"}]";

  @Test
  void anAddressOfAnotherClusterIsRefused() {
    try (MockPveServer first = new MockPveServer()) {
      Map<String, String> credentials = with(second.baseUrl());
      for (int i = 0; i < 2; i++) {
        first.enqueueGet("/api2/json/cluster/status", CLUSTER.formatted(1, "10.0.0.2"));
      }
      second.enqueueGet("/api2/json/cluster/status", CLUSTER.formatted(0, "10.0.0.2"));
      second.enqueueGet("/api2/json/cluster/status", CLUSTER.formatted(0, "10.9.9.9"));

      ProxmoxClusterMembership.verify(first.baseUrl(), credentials);
      var refused =
          assertThrows(
              IllegalArgumentException.class,
              () -> ProxmoxClusterMembership.verify(first.baseUrl(), credentials));

      assertEquals(
          second.baseUrl() + " does not belong to the Proxmox cluster of " + first.baseUrl(),
          refused.getMessage());
    }
  }

  @Test
  void theNodesOfAClusterAreOffered() {
    String node = "{\"type\":\"node\",\"name\":\"%s\",\"ip\":\"%s\",\"online\":%d,\"local\":%d}";
    String nodes =
        node.formatted("pve1", "10.0.0.1", 1, 1) + "," + node.formatted("pve2", "fd00::2", 0, 0);
    second.enqueueGet(
        "/api2/json/cluster/status", "[{\"type\":\"cluster\",\"name\":\"c\"}," + nodes + "]");
    second.enqueueGet("/api2/json/cluster/status", "[" + nodes + "]");

    assertEquals(
        List.of(
            new ProxmoxClusterMembership.Node("pve1", "https://10.0.0.1:8006", true, true),
            new ProxmoxClusterMembership.Node("pve2", "https://[fd00::2]:8006", false, false)),
        ProxmoxClusterMembership.nodes(second.baseUrl(), Map.of("apiToken", "t")));
    assertEquals(
        List.of(), ProxmoxClusterMembership.nodes(second.baseUrl(), Map.of("apiToken", "t")));
  }

  @Test
  void anAddressThatIsDownOrListedTwiceIsRefused() {
    second.enqueueGet("/api2/json/cluster/status", CLUSTER.formatted(1, "10.0.0.2"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ProxmoxClusterMembership.verify(second.baseUrl(), with(down)));
    assertThrows(
        IllegalArgumentException.class,
        () -> ProxmoxClusterMembership.verify(second.baseUrl(), with(second.baseUrl())));
  }
}
