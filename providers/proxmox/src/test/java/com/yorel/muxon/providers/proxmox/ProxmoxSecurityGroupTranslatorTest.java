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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxFirewall.FirewallRule;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.Policy;
import com.yorel.muxon.providers.proxmox.ProxmoxSecurityGroupTranslator.RuleIntent;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Golden translation for every protocol and direction, plus SG-to-SG address learning. */
class ProxmoxSecurityGroupTranslatorTest {

  private static final UUID GROUP = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID PEER = UUID.fromString("22222222-2222-2222-2222-222222222222");

  @Test
  void translatesEveryProtocolAndDirection() {
    Policy policy =
        ProxmoxSecurityGroupTranslator.translate(
            GROUP,
            List.of(
                new RuleIntent("INGRESS", "TCP", 443, 443, null, null),
                new RuleIntent("INGRESS", "TCP", 8000, 8999, "10.1.0.0/16", null),
                new RuleIntent("EGRESS", "UDP", 53, null, "10.2.0.0/16", null),
                new RuleIntent("INGRESS", "ICMP", null, null, null, null),
                new RuleIntent("EGRESS", "ICMP", 8, 0, null, null),
                new RuleIntent("INGRESS", "ALL", null, null, "192.0.2.0/24", null),
                new RuleIntent("EGRESS", "ALL", 1, 2, null, null)),
            Map.of());

    List<FirewallRule> rules = policy.rules();
    assertEquals(9, rules.size());
    assertRule(rules.get(0), "in", "ACCEPT", "tcp", null, null, "443");
    assertRule(rules.get(1), "in", "ACCEPT", "tcp", "10.1.0.0/16", null, "8000:8999");
    assertRule(rules.get(2), "out", "ACCEPT", "udp", null, "10.2.0.0/16", "53");
    assertRule(rules.get(3), "in", "ACCEPT", "icmp", null, null, null);
    assertRule(rules.get(4), "out", "ACCEPT", "icmp", null, null, null);
    assertRule(rules.get(5), "in", "ACCEPT", null, "192.0.2.0/24", null, null);
    assertRule(rules.get(6), "out", "ACCEPT", null, null, null, null);
    assertRule(rules.get(7), "in", "DROP", null, null, null, null);
    assertRule(rules.get(8), "out", "ACCEPT", null, null, null, null);
    assertTrue(ProxmoxSecurityGroupNames.ownedBy(rules.get(0).comment(), GROUP));
    assertEquals("sg", policy.groupName().substring(0, 2));
    assertEquals(8, policy.groupName().length());
  }

  @Test
  void unknownPeerAddressesGrantNoAccessUntilDiscovered() {
    Policy empty =
        ProxmoxSecurityGroupTranslator.translate(
            GROUP, List.of(new RuleIntent("INGRESS", "TCP", 22, 22, null, PEER)), Map.of());
    assertEquals(ProxmoxSecurityGroupNames.ipSetRef(PEER), empty.rules().get(0).source());
    assertTrue(empty.ipSets().get(0).cidrs().isEmpty());
    assertFalse(empty.ipSets().get(0).cidrs().contains("10.0.0.9/32"));

    Policy learned =
        ProxmoxSecurityGroupTranslator.translate(
            GROUP,
            List.of(new RuleIntent("INGRESS", "TCP", 22, 22, null, PEER)),
            Map.of(PEER, List.of("10.0.0.5", "10.0.0.8")));
    assertEquals(List.of("10.0.0.5/32", "10.0.0.8/32"), learned.ipSets().get(0).cidrs());
    assertFalse(learned.ipSets().get(0).cidrs().contains("10.0.0.9/32"));
    assertEquals(empty.rules().get(0).source(), learned.rules().get(0).source());
  }

  @Test
  void foreignCommentIsNotOwned() {
    assertFalse(ProxmoxSecurityGroupNames.ownedBy("operator rule", GROUP));
    assertTrue(
        ProxmoxSecurityGroupNames.ownedBy(
            ProxmoxSecurityGroupNames.comment(GROUP, "abcdabcd"), GROUP));
  }

  private static void assertRule(
      FirewallRule rule,
      String type,
      String action,
      String proto,
      String source,
      String dest,
      String dport) {
    assertEquals(type, rule.type());
    assertEquals(action, rule.action());
    assertEquals(proto, rule.proto());
    assertEquals(source, rule.source());
    assertEquals(dest, rule.dest());
    assertEquals(dport, rule.dport());
    if (proto == null) {
      assertNull(rule.proto());
    }
  }
}
