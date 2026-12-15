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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupApplier.Plan;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.Policy;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.RuleIntent;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Deny-first install, unmanaged-rule preservation, and idempotent revision replacement. */
class ProxmoxSecurityGroupApplierTest {

  private static final UUID GROUP = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID PEER = UUID.fromString("22222222-2222-2222-2222-222222222222");

  @Test
  void planLeavesOperatorRulesAndDropsOnlyStaleManagedOnes() {
    Policy policy =
        ProxmoxSecurityGroupTranslator.translate(
            GROUP, List.of(new RuleIntent("INGRESS", "TCP", 443, null, null, null)), Map.of());
    FirewallRule operator =
        new FirewallRule(
            0, "in", "ACCEPT", "tcp", null, null, null, "22", "operator", true, null, null);
    FirewallRule stale =
        new FirewallRule(
            3,
            "in",
            "ACCEPT",
            "tcp",
            null,
            null,
            null,
            "1",
            ProxmoxSecurityGroupNames.comment(GROUP, "oldrev00"),
            true,
            null,
            null);
    Plan plan = ProxmoxSecurityGroupApplier.plan(List.of(operator, stale), policy);
    assertEquals(List.of(3), plan.deletes().stream().map(FirewallRule::pos).toList());
    assertEquals("DROP", plan.adds().get(0).rule().action());
    assertTrue(plan.adds().stream().anyMatch(add -> "ACCEPT".equals(add.rule().action())));
  }

  @Test
  void denyIsPostedBeforeAllowsAndRetryAddsNothing() {
    MockPveServer server = new MockPveServer();
    try {
      Policy policy =
          ProxmoxSecurityGroupTranslator.translate(
              GROUP, List.of(new RuleIntent("INGRESS", "TCP", 443, null, null, null)), Map.of());
      String group = policy.groupName();
      String rulesPath = "/api2/json/cluster/firewall/groups/" + group;
      server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
      server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
      server.enqueue("POST", "/api2/json/cluster/firewall/groups", 200, "{\"data\":null}");
      server.enqueueGet(rulesPath, "[]");
      server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
      server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
      server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
      server.enqueueGet(rulesPath, observed(policy));

      applier(server).applyGroup(policy);

      List<String> bodies =
          server.requests().stream()
              .filter(
                  request -> "POST".equals(request.method()) && rulesPath.equals(request.rawPath()))
              .map(request -> request.body())
              .toList();
      assertTrue(bodies.get(0).contains("action=DROP"));
      assertTrue(
          bodies.stream()
              .anyMatch(body -> body.contains("action=ACCEPT") && body.contains("pos=0")));
      assertEquals(3, bodies.size());

      String owned =
          "[{\"group\":\""
              + group
              + "\",\"comment\":\""
              + ProxmoxSecurityGroupNames.comment(GROUP, policy.revision())
              + "\"}]";
      server.enqueueGet("/api2/json/cluster/firewall/groups", owned);
      server.enqueueGet("/api2/json/cluster/firewall/groups", owned);
      server.enqueueGet(rulesPath, observed(policy));
      server.enqueueGet(rulesPath, observed(policy));
      applier(server).applyGroup(policy);
      assertEquals(3, server.countRequests("POST", rulesPath));
    } finally {
      server.close();
    }
  }

  @Test
  void foreignGroupIsNeverModified() {
    MockPveServer server = new MockPveServer();
    try {
      Policy policy = ProxmoxSecurityGroupTranslator.translate(GROUP, List.of(), Map.of());
      server.enqueueGet(
          "/api2/json/cluster/firewall/groups",
          "[{\"group\":\"" + policy.groupName() + "\",\"comment\":\"operator\"}]");
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> applier(server).applyGroup(policy));
      assertTrue(failure.getMessage().contains("not modified"));
      assertEquals(0, server.countRequests("POST", "/api2/json/cluster/firewall/groups"));
    } finally {
      server.close();
    }
  }

  @Test
  void learnedAddressIsAddedOnceAndUnknownAddressIsOmitted() {
    MockPveServer server = new MockPveServer();
    try {
      Policy first =
          ProxmoxSecurityGroupTranslator.translate(
              GROUP,
              List.of(new RuleIntent("INGRESS", "TCP", 22, 22, null, PEER)),
              Map.of(PEER, List.of("10.0.0.5")));
      String set = ProxmoxSecurityGroupNames.ipSetName(PEER);
      String setPath = "/api2/json/cluster/firewall/ipset/" + set;
      enqueueFreshGroup(server, first);
      server.enqueueGet("/api2/json/cluster/firewall/ipset", "[]");
      server.enqueueGet("/api2/json/cluster/firewall/ipset", "[]");
      server.enqueue("POST", "/api2/json/cluster/firewall/ipset", 200, "{\"data\":null}");
      server.enqueueGet(setPath, "[]");
      server.enqueue("POST", setPath, 200, "{\"data\":null}");
      applier(server).applyGroup(first);
      assertTrue(server.lastRequest("POST", setPath).body().contains("cidr=10.0.0.5%2F32"));
      assertFalsePosted(server, setPath, "10.0.0.9");

      Policy second =
          ProxmoxSecurityGroupTranslator.translate(
              GROUP,
              List.of(new RuleIntent("INGRESS", "TCP", 22, 22, null, PEER)),
              Map.of(PEER, List.of("10.0.0.5", "10.0.0.8")));
      String ownedGroup =
          "[{\"group\":\""
              + first.groupName()
              + "\",\"comment\":\""
              + ProxmoxSecurityGroupNames.comment(GROUP, second.revision())
              + "\"}]";
      String ownedSet =
          "[{\"name\":\""
              + set
              + "\",\"comment\":\""
              + ProxmoxSecurityGroupNames.comment(PEER, first.revision())
              + "\"}]";
      server.enqueueGet("/api2/json/cluster/firewall/groups", ownedGroup);
      server.enqueueGet("/api2/json/cluster/firewall/groups", ownedGroup);
      server.enqueueGet("/api2/json/cluster/firewall/ipset", ownedSet);
      server.enqueueGet("/api2/json/cluster/firewall/ipset", ownedSet);
      server.enqueueGet(
          setPath,
          "[{\"cidr\":\"10.0.0.5/32\",\"comment\":\""
              + ProxmoxSecurityGroupNames.comment(PEER, first.revision())
              + "\"}]");
      server.enqueue("POST", setPath, 200, "{\"data\":null}");
      String rulesPath = "/api2/json/cluster/firewall/groups/" + first.groupName();
      server.enqueueGet(rulesPath, observed(second));
      server.enqueueGet(rulesPath, observed(second));
      applier(server).applyGroup(second);
      assertEquals(2, server.countRequests("POST", setPath));
      assertTrue(server.lastRequest("POST", setPath).body().contains("cidr=10.0.0.8%2F32"));
    } finally {
      server.close();
    }
  }

  @Test
  void applyFailureSelectsCreationFailed() {
    MockPveServer server = new MockPveServer();
    try {
      Policy policy = ProxmoxSecurityGroupTranslator.translate(GROUP, List.of(), Map.of());
      server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
      server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
      server.enqueue("POST", "/api2/json/cluster/firewall/groups", 500, "{\"errors\":{}}");
      assertThrows(RuntimeException.class, () -> applier(server).applyGroup(policy));
      assertEquals(
          0,
          server.countRequests("POST", "/api2/json/cluster/firewall/groups/" + policy.groupName()));
    } finally {
      server.close();
    }
  }

  private static void enqueueFreshGroup(MockPveServer server, Policy policy) {
    String rulesPath = "/api2/json/cluster/firewall/groups/" + policy.groupName();
    server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
    server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
    server.enqueue("POST", "/api2/json/cluster/firewall/groups", 200, "{\"data\":null}");
    server.enqueueGet(rulesPath, "[]");
    server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
    server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
    server.enqueue("POST", rulesPath, 200, "{\"data\":null}");
    server.enqueueGet(rulesPath, observed(policy));
  }

  private static String observed(Policy policy) {
    StringBuilder json = new StringBuilder("[");
    int pos = 0;
    for (FirewallRule rule : policy.rules()) {
      if (pos > 0) {
        json.append(',');
      }
      json.append("{\"pos\":")
          .append(pos)
          .append(",\"type\":\"")
          .append(rule.type())
          .append("\",\"action\":\"")
          .append(rule.action())
          .append("\",\"enable\":1,\"comment\":\"")
          .append(rule.comment())
          .append('"');
      if (rule.proto() != null) {
        json.append(",\"proto\":\"").append(rule.proto()).append('"');
      }
      if (rule.dport() != null) {
        json.append(",\"dport\":\"").append(rule.dport()).append('"');
      }
      if (rule.source() != null) {
        json.append(",\"source\":\"").append(rule.source()).append('"');
      }
      json.append('}');
      pos++;
    }
    return json.append(']').toString();
  }

  private static void assertFalsePosted(MockPveServer server, String path, String needle) {
    assertTrue(
        server.requests().stream()
            .filter(request -> path.equals(request.rawPath()))
            .noneMatch(request -> request.body().contains(needle)));
  }

  private static ProxmoxSecurityGroupApplier applier(MockPveServer server) {
    return new ProxmoxSecurityGroupApplier(
        new ProxmoxFirewallAdmin(new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"))));
  }
}
