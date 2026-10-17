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

import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.IpSetEntry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxFirewallAdminTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxFirewallAdmin admin() {
    return new ProxmoxFirewallAdmin(
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")));
  }

  @Test
  void ensureGroupCreatesOnceWithOwnershipComment() {
    server.enqueueGet("/api2/json/cluster/firewall/groups", "[]");
    server.enqueue("POST", "/api2/json/cluster/firewall/groups", 200, "{\"data\":null}");
    server.enqueueGet(
        "/api2/json/cluster/firewall/groups", "[{\"group\":\"muxon-sg-web\"}]");

    assertTrue(admin().ensureGroup("muxon-sg-web", "muxon:sg=web"));
    assertFalse(admin().ensureGroup("muxon-sg-web", "muxon:sg=web"));

    String body = server.lastRequest("POST", "/api2/json/cluster/firewall/groups").body();
    assertTrue(body.contains("group=muxon-sg-web"));
    assertTrue(body.contains("comment=muxon%3Asg%3Dweb"));
    assertEquals(1, server.countRequests("POST", "/api2/json/cluster/firewall/groups"));
  }

  @Test
  void addGroupRulePostsPveParams() {
    server.enqueue("POST", "/api2/json/cluster/firewall/groups/muxon-sg-web", 200, "{\"data\":null}");

    admin()
        .addGroupRule(
            "muxon-sg-web",
            new FirewallRule(
                null, "in", "ACCEPT", "tcp", null, null, null, "443", "https", true, null, null));

    String body =
        server.lastRequest("POST", "/api2/json/cluster/firewall/groups/muxon-sg-web").body();
    assertTrue(body.contains("type=in"));
    assertTrue(body.contains("action=ACCEPT"));
    assertTrue(body.contains("proto=tcp"));
    assertTrue(body.contains("dport=443"));
    assertTrue(body.contains("enable=1"));
  }

  @Test
  void listGroupRulesParsesRows() {
    server.enqueueGet(
        "/api2/json/cluster/firewall/groups/muxon-sg-web",
        "[{\"pos\":0,\"type\":\"in\",\"action\":\"ACCEPT\",\"proto\":\"tcp\",\"dport\":\"443\",\"enable\":1},"
            + "{\"pos\":1,\"type\":\"out\",\"action\":\"muxon-sg-db\",\"enable\":0}]");

    List<FirewallRule> rules = admin().listGroupRules("muxon-sg-web");

    assertEquals(2, rules.size());
    assertEquals("443", rules.get(0).dport());
    assertTrue(rules.get(0).enable());
    assertEquals("muxon-sg-db", rules.get(1).action());
    assertFalse(rules.get(1).enable());
  }

  @Test
  void referenceSecurityGroupUsesGroupNameAsAction() {
    server.enqueue(
        "POST", "/api2/json/nodes/pve1/qemu/100/firewall/rules", 200, "{\"data\":null}");

    admin().referenceSecurityGroup("pve1", 100, "in", "muxon-sg-web");

    String body =
        server.lastRequest("POST", "/api2/json/nodes/pve1/qemu/100/firewall/rules").body();
    assertTrue(body.contains("type=in"));
    assertTrue(body.contains("action=muxon-sg-web"));
  }

  @Test
  void groupReferenceRejectsBadDirection() {
    assertThrows(
        IllegalArgumentException.class,
        () -> FirewallRule.groupReference("sideways", "muxon-sg-web"));
    assertThrows(
        IllegalArgumentException.class,
        () -> admin().referenceSecurityGroup("pve1", 100, "sideways", "muxon-sg-web"));
  }

  @Test
  void vmFirewallFlagAndNicRewireTargetVmPaths() {
    server.enqueue(
        "PUT", "/api2/json/nodes/pve1/qemu/100/firewall/options", 200, "{\"data\":null}");
    server.enqueue("PUT", "/api2/json/nodes/pve1/qemu/100/config", 200, "{\"data\":null}");

    admin().setVmFirewallEnabled("pve1", 100, true);
    admin().updateQemuNic("pve1", 100, "net0", "virtio=AA:BB:CC:DD:EE:FF,bridge=vnet-10,firewall=1");

    assertTrue(
        server
            .lastRequest("PUT", "/api2/json/nodes/pve1/qemu/100/firewall/options")
            .body()
            .contains("enable=1"));
    assertTrue(
        server
            .lastRequest("PUT", "/api2/json/nodes/pve1/qemu/100/config")
            .body()
            .contains("net0="));
  }

  @Test
  void ipSetLifecycleUsesEncodedCidrPaths() {
    server.enqueueGet("/api2/json/cluster/firewall/ipset", "[]");
    server.enqueue("POST", "/api2/json/cluster/firewall/ipset", 200, "{\"data\":null}");
    server.enqueue("POST", "/api2/json/cluster/firewall/ipset/office", 200, "{\"data\":null}");
    server.enqueue(
        "DELETE",
        "/api2/json/cluster/firewall/ipset/office/10.0.0.0%2F24",
        200,
        "{\"data\":null}");

    assertTrue(admin().ensureIpSet("office", "muxon:sg=web"));
    admin().addIpSetEntry("office", new IpSetEntry("10.0.0.0/24", "hq", false));
    admin().deleteIpSetEntry("office", "10.0.0.0/24");

    String entryBody =
        server.lastRequest("POST", "/api2/json/cluster/firewall/ipset/office").body();
    assertTrue(entryBody.contains("cidr=10.0.0.0%2F24"));
    assertEquals(
        1,
        server.countRequests(
            "DELETE", "/api2/json/cluster/firewall/ipset/office/10.0.0.0%2F24"));
  }
}
