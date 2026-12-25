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
package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class EdgeNodeReadinessTest {

  private static final String VALID =
      """
      {"providerVmId":"100","providerNode":"pve1","agentIdentity":"edge-trusted",
      "publicBridge":"vmbr1","attachmentMode":"VLAN_TRUNK","maxNics":8,"maxSubnets":16,
      "managementEndpoint":"10.1.0.5:7443"}
      """;

  @Test
  void malformedCapabilitiesCannotBecomeReady() {
    EdgeNodeReadiness.Assessment missing =
        EdgeNodeReadiness.evaluate("{", (endpoint, identity) -> true);
    assertFalse(missing.ready());
    assertTrue(missing.errors().get(0).contains("JSON"));

    EdgeNodeReadiness.Assessment incomplete =
        EdgeNodeReadiness.evaluate("{\"providerVmId\":\"100\"}", (endpoint, identity) -> true);
    assertFalse(incomplete.ready());
  }

  @Test
  void unreachableApplianceCannotBecomeReady() {
    EdgeNodeReadiness.Assessment assessment =
        EdgeNodeReadiness.evaluate(VALID, (endpoint, identity) -> false);
    assertFalse(assessment.ready());
    assertTrue(assessment.errors().get(0).contains("unreachable"));
  }

  @Test
  void theNetworkOfTheUplinkMustBeANetworkWithTheRouter() {
    assertTrue(withUplink("192.168.0.1", "192.168.0.0/24").ready());
    assertTrue(withUplink("192.168.0.1", "192.168.0.7/24").ready());
    for (String wrong : List.of("192.168.0.0", "0.0.0.0/0", "192.168.0.0/33", "lan")) {
      assertTrue(
          withUplink("192.168.0.1", wrong).errors().get(0).contains("must be an IPv4 network"));
    }
    assertTrue(withUplink("10.0.0.1", "192.168.0.0/24").errors().get(0).contains("must contain"));
  }

  private static EdgeNodeReadiness.Assessment withUplink(String router, String network) {
    String uplink =
        ",\"upstreamNextHop\":\"" + router + "\",\"upstreamOnLinkCidr\":\"" + network + "\"}";
    return EdgeNodeReadiness.evaluate(
        VALID.strip().replaceFirst("}$", uplink), (endpoint, identity) -> true);
  }

  @Test
  void reachableApplianceWithCompleteCapabilitiesIsReady() {
    EdgeNodeReadiness.Assessment assessment =
        EdgeNodeReadiness.evaluate(VALID, (endpoint, identity) -> "edge-trusted".equals(identity));
    assertTrue(assessment.ready());
    assertEquals(List.of(), assessment.errors());
  }
}
