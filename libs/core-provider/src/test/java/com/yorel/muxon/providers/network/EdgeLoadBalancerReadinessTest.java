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

import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EdgeLoadBalancerReadinessTest {

  private static final UUID LB = UUID.fromString("66666666-6666-6666-6666-666666666666");

  @Test
  void tcpAndUdpWithTargetsAreActive() {
    EdgeLoadBalancerReadiness.Assessment assessment =
        EdgeLoadBalancerReadiness.evaluate(balancer("INTERNAL", "10.0.1.5", "TCP", "10.0.1.10"), 8);
    assertTrue(assessment.active());
    assertEquals("ACTIVE", EdgeLoadBalancerReadiness.status(assessment));
  }

  @Test
  void invalidInputStaysPending() {
    assertFalse(
        EdgeLoadBalancerReadiness.evaluate(balancer("INTERNAL", "10.0.1.5", "HTTP", "10.0.1.10"), 8)
            .active());
    assertFalse(
        EdgeLoadBalancerReadiness.evaluate(balancer("INTERNET_FACING", "", "TCP", "10.0.1.10"), 8)
            .active());
    assertFalse(
        EdgeLoadBalancerReadiness.evaluate(balancer("INTERNAL", "10.0.1.5", "TCP", ""), 8)
            .active());
    assertFalse(
        EdgeLoadBalancerReadiness.evaluate(balancer("INTERNAL", "10.0.1.5", "UDP", "10.0.1.10"), 0)
            .active());
    EdgeLoadBalancer negative =
        new EdgeLoadBalancer(
            LB,
            "INTERNAL",
            "10.0.1.5",
            List.of(
                new EdgeListener("TCP", 80, 8080, List.of(new EdgeTarget("10.0.1.10", 8080, -1)))));
    EdgeLoadBalancerReadiness.Assessment assessment =
        EdgeLoadBalancerReadiness.evaluate(negative, 8);
    assertFalse(assessment.active());
    assertEquals("PENDING", EdgeLoadBalancerReadiness.status(assessment));
  }

  private static EdgeLoadBalancer balancer(
      String scheme, String frontend, String protocol, String target) {
    return new EdgeLoadBalancer(
        LB,
        scheme,
        frontend,
        List.of(new EdgeListener(protocol, 80, 8080, List.of(new EdgeTarget(target, 8080, 1)))));
  }
}
