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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.ManagedZone;
import com.yorel.muxon.providers.network.ManagedZoneSpec;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Against answers as Proxmox gives them. */
class ProxmoxManagedZonesTest {

  private static final String ZONES = "/api2/json/cluster/sdn/zones";
  private static final String RULES = "/api2/json/cluster/firewall/rules";
  private static final String UPID = "UPID:pve1:0001:0002:0003:reloadnetworkall::root@pam:";
  private static final UUID NETWORK = UUID.fromString("7b0f0c0e-3b8e-4a43-9d4d-0d3a0f5a1c11");
  private static final String ZONE = ProxmoxManagedZones.zoneFor(NETWORK);
  private static final String COMMENT = "muxon vxlan network=" + NETWORK;

  private final MockPveServer server = new MockPveServer();
  private final AtomicInteger claims = new AtomicInteger();
  private ProxmoxManagedZones zones;

  @BeforeEach
  void setUp() {
    zones =
        new ProxmoxManagedZones(
            new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")),
            new ProxmoxSdnApplyCoordinator(
                () -> ExclusiveWork.withinProcess().claim("sdn", Duration.ZERO)),
            Duration.ZERO,
            duration -> {});
  }

  @AfterEach
  void tearDown() {
    server.close();
  }

  private static ManagedZoneSpec spec(boolean claimed, Integer mtu, Map<String, String> known) {
    return new ManagedZoneSpec(NETWORK, ZONE, "vmbr0", null, claimed, mtu, known);
  }

  private void rights(String json) {
    server.enqueueGet("/api2/json/access/permissions", "{\"/\":" + json + "}");
  }

  /** Two nodes, where the second one is offline when {@code second} is null. */
  private void cluster(String first, String second) {
    rights("{\"Sys.Audit\":1,\"SDN.Audit\":1,\"SDN.Allocate\":1,\"Sys.Modify\":1}");
    for (int i = 0; i < 3; i++) {
      server.enqueueGet(
          "/api2/json/nodes",
          "[{\"node\":\"pve1\",\"status\":\"online\"},{\"node\":\"pve2\",\"status\":\""
              + (second == null ? "offline" : "online")
              + "\"}]");
    }
    server.enqueueGet("/api2/json/nodes/pve1/network", "[" + first + "]");
    if (second != null) {
      server.enqueueGet("/api2/json/nodes/pve2/network", "[" + second + "]");
    }
  }

  private static String bridge(String address, int mtu) {
    return "{\"iface\":\"vmbr0\",\"type\":\"bridge\",\"active\":1,\"mtu\":"
        + mtu
        + (address == null ? "" : ",\"address\":\"" + address + "\"")
        + "}";
  }

  private void nodesShow(String zonesJson) {
    server.enqueueGet("/api2/json/nodes/pve1/sdn/zones", zonesJson);
    server.enqueueGet("/api2/json/nodes/pve2/sdn/zones", zonesJson);
  }

  private void applyWorks() {
    server.enqueue("PUT", "/api2/json/cluster/sdn", 200, "{\"data\":\"" + UPID + "\"}");
    server.enqueueGet(
        "/api2/json/nodes/pve1/tasks/" + ProxmoxApiClient.encodeSegment(UPID) + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");
  }

  private static String available() {
    return "[{\"zone\":\"" + ZONE + "\",\"status\":\"available\"}]";
  }

  private NetworkProviderException refused(ManagedZoneSpec spec) {
    NetworkProviderException refused =
        assertThrows(
            NetworkProviderException.class, () -> zones.ensure(spec, claims::incrementAndGet));
    assertEquals(0, server.countRequests("POST", ZONES));
    assertEquals(0, server.countRequests("PUT", ZONES + "/" + ZONE));
    assertEquals(0, server.countRequests("POST", RULES));
    return refused;
  }

  @Test
  void nameIsValidInProxmox() {
    assertTrue(ZONE.matches("[a-z][a-z0-9]{1,7}"), ZONE);
  }

  @Test
  void createsTheZoneAndTheRuleWithTheAddressesOfAllNodes() {
    cluster(bridge("192.168.0.11", 9000), bridge("192.168.0.12", 1500));
    server.enqueueGet(ZONES, "[]");
    server.enqueueGet(RULES, "[]");
    server.enqueue("POST", RULES, 200, "{\"data\":null}");
    server.enqueue("POST", ZONES, 200, "{\"data\":null}");
    applyWorks();
    nodesShow(available());

    ManagedZone zone = zones.ensure(spec(false, null, null), claims::incrementAndGet);

    assertEquals(1450, zone.mtu(), "the smallest underlay counts");
    assertEquals(Map.of("pve1", "192.168.0.11", "pve2", "192.168.0.12"), zone.peers());
    assertEquals(1, claims.get());
    String created = server.lastRequest("POST", ZONES).body();
    assertTrue(created.contains("peers=192.168.0.11%2C192.168.0.12"), created);
    assertTrue(created.contains("mtu=1450"), created);
    String rule = server.lastRequest("POST", RULES).body();
    assertTrue(rule.contains("dport=4789"), rule);
    assertTrue(rule.contains("source=192.168.0.11%2C192.168.0.12"), rule);
    assertTrue(rule.contains("dest=192.168.0.11%2C192.168.0.12"), rule);
  }

  @Test
  void nothingIsChangedWhenTheClusterMatches() {
    cluster(bridge("192.168.0.11", 1500), bridge("192.168.0.12", 1500));
    server.enqueueGet(
        ZONES,
        "[{\"zone\":\""
            + ZONE
            + "\",\"type\":\"vxlan\",\"peers\":\"192.168.0.12,192.168.0.11\",\"mtu\":1450}]");
    server.enqueueGet(
        RULES,
        "[{\"pos\":0,\"type\":\"in\",\"action\":\"ACCEPT\",\"proto\":\"udp\",\"dport\":\"4789\","
            + "\"source\":\"192.168.0.11,192.168.0.12\",\"dest\":\"192.168.0.11,192.168.0.12\","
            + "\"enable\":1,\"comment\":\""
            + COMMENT
            + "\"}]");
    nodesShow(available());

    zones.ensure(spec(true, 1450, null), claims::incrementAndGet);

    assertEquals(0, claims.get());
    assertTrue(server.requests().stream().allMatch(request -> request.method().equals("GET")));
  }

  @Test
  void anInterruptedCreationContinuesWithTheSameZone() {
    cluster(bridge("192.168.0.11", 1500), bridge("192.168.0.12", 1500));
    server.enqueueGet(
        ZONES,
        "[{\"zone\":\""
            + ZONE
            + "\",\"type\":\"vxlan\",\"peers\":\"192.168.0.11,192.168.0.12\",\"mtu\":1450}]");
    server.enqueueGet(RULES, "[]");
    server.enqueue("POST", RULES, 200, "{\"data\":null}");
    nodesShow("[]");
    applyWorks();
    nodesShow(available());

    zones.ensure(spec(true, null, null), claims::incrementAndGet);

    assertEquals(0, server.countRequests("POST", ZONES));
    assertEquals(1, server.countRequests("PUT", "/api2/json/cluster/sdn"));
  }

  @Test
  void anOfflineNodeStaysAPeer() {
    cluster(bridge("192.168.0.11", 1500), null);
    server.enqueueGet(ZONES, "[]");
    server.enqueueGet(RULES, "[]");
    server.enqueue("POST", RULES, 200, "{\"data\":null}");
    server.enqueue("POST", ZONES, 200, "{\"data\":null}");
    applyWorks();
    server.enqueueGet("/api2/json/nodes/pve1/sdn/zones", available());

    ManagedZone zone =
        zones.ensure(
            spec(true, 1450, Map.of("pve2", "192.168.0.12", "gone", "192.168.0.13")),
            claims::incrementAndGet);

    assertEquals(Map.of("pve1", "192.168.0.11", "pve2", "192.168.0.12"), zone.peers());
  }

  @Test
  void anOfflineNodeThatWasNeverSeenIsTriedAgainLater() {
    cluster(bridge("192.168.0.11", 1500), null);

    NetworkProviderException refused = refused(spec(false, null, null));

    assertEquals(ProviderErrorCategory.UNAVAILABLE, refused.getCategory());
    assertTrue(refused.getMessage().contains("pve2"));
  }

  @Test
  void aNodeWithoutAnAddressIsNamed() {
    cluster(bridge("192.168.0.11", 1500), bridge(null, 1500));

    NetworkProviderException refused = refused(spec(false, null, null));

    assertEquals(ProviderErrorCategory.INVALID_CONFIGURATION, refused.getCategory());
    assertTrue(refused.getMessage().contains("pve2"));
    assertTrue(refused.getMessage().contains("vmbr0"));
  }

  @Test
  void aNodeWithASmallerMtuThanTheZoneIsNamed() {
    cluster(bridge("192.168.0.11", 9000), bridge("192.168.0.12", 1500));

    assertTrue(refused(spec(true, 8950, null)).getMessage().contains("pve2"));
  }

  @Test
  void aZoneOfSomeoneElseIsAConflict() {
    cluster(bridge("192.168.0.11", 1500), bridge("192.168.0.12", 1500));
    server.enqueueGet(ZONES, "[{\"zone\":\"" + ZONE + "\",\"type\":\"vxlan\"}]");

    assertEquals(ProviderErrorCategory.CONFLICT, refused(spec(false, null, null)).getCategory());
    assertEquals(0, claims.get());
  }

  @Test
  void aMissingRightIsNamed() {
    rights("{\"Sys.Audit\":1,\"SDN.Audit\":1,\"Sys.Modify\":1}");

    NetworkProviderException refused = refused(spec(false, null, null));

    assertEquals(ProviderErrorCategory.PERMISSION_DENIED, refused.getCategory());
    assertTrue(refused.getMessage().contains("SDN.Allocate"));
  }

  @Test
  void aZoneThatWasNeverCreatedIsNotDeleted() {
    zones.delete(spec(false, null, null));

    assertTrue(server.requests().isEmpty());
  }

  @Test
  void deletesTheZoneAndOnlyItsOwnRule() {
    cluster(bridge("192.168.0.11", 1500), bridge("192.168.0.12", 1500));
    server.enqueueGet(ZONES, "[{\"zone\":\"" + ZONE + "\",\"type\":\"vxlan\"}]");
    server.enqueueGet("/api2/json/cluster/sdn/vnets", "[{\"vnet\":\"other\",\"zone\":\"lab\"}]");
    server.enqueue("DELETE", ZONES + "/" + ZONE, 200, "{\"data\":null}");
    applyWorks();
    nodesShow("[{\"zone\":\"lab\",\"status\":\"available\"}]");
    server.enqueueGet(
        RULES, "[{\"pos\":0,\"comment\":\"ssh\"},{\"pos\":1,\"comment\":\"" + COMMENT + "\"}]");
    server.enqueue("DELETE", RULES + "/1", 200, "{\"data\":null}");

    zones.delete(spec(true, 1450, null));

    assertEquals(1, server.countRequests("DELETE", ZONES + "/" + ZONE));
    assertEquals(1, server.countRequests("DELETE", RULES + "/1"));
    assertEquals(0, server.countRequests("DELETE", RULES + "/0"));
  }

  @Test
  void aZoneWithNetworksIsNotDeleted() {
    cluster(bridge("192.168.0.11", 1500), bridge("192.168.0.12", 1500));
    server.enqueueGet(ZONES, "[{\"zone\":\"" + ZONE + "\",\"type\":\"vxlan\"}]");
    server.enqueueGet(
        "/api2/json/cluster/sdn/vnets", "[{\"vnet\":\"other\",\"zone\":\"" + ZONE + "\"}]");

    assertFalse(
        assertThrows(NetworkProviderException.class, () -> zones.delete(spec(true, 1450, null)))
            .isRetryable());
    assertEquals(0, server.countRequests("DELETE", ZONES + "/" + ZONE));
  }
}
