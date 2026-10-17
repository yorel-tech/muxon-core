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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** Serialization round-trip + digest stability for {@link EdgeDesiredState}. */
class EdgeDesiredStateTest {

  private EdgeDesiredState sample(long generation) {
    UUID vpc = UUID.fromString("11111111-1111-1111-1111-111111111111");
    UUID edge = UUID.fromString("22222222-2222-2222-2222-222222222222");
    UUID subnet = UUID.fromString("33333333-3333-3333-3333-333333333333");
    UUID fip = UUID.fromString("44444444-4444-4444-4444-444444444444");
    UUID vm = UUID.fromString("55555555-5555-5555-5555-555555555555");
    UUID lb = UUID.fromString("66666666-6666-6666-6666-666666666666");
    return new EdgeDesiredState(
        vpc,
        edge,
        generation,
        null,
        List.of(new EdgeDesiredState.EdgeSubnetAttachment(subnet, "10.20.0.0/24", "10.20.0.1", "mx4f7k2q")),
        List.of(new EdgeDesiredState.EdgeRoute("0.0.0.0/0", "INTERNET_GATEWAY", "uplink")),
        List.of(
            new EdgeDesiredState.EdgeFloatingIp(
                fip, "203.0.113.10", "10.20.0.11", vm)),
        List.of(),
        List.of(),
        List.of(
            new EdgeDesiredState.EdgeLoadBalancer(
                lb,
                "INTERNAL",
                "10.20.0.100",
                List.of(
                    new EdgeDesiredState.EdgeListener(
                        "TCP",
                        80,
                        8080,
                        List.of(new EdgeDesiredState.EdgeTarget("10.20.0.11", 8080, 1)))))));
  }

  @Test
  void digestIsStableForIdenticalInput() {
    EdgeDesiredState first = sample(7).withDigest();
    EdgeDesiredState second = sample(7).withDigest();
    assertEquals(first.digest(), second.digest());
  }

  @Test
  void digestChangesAcrossGenerations() {
    assertNotEquals(sample(7).withDigest().digest(), sample(8).withDigest().digest());
  }

  @Test
  void jacksonRoundTripPreservesState() throws Exception {
    ObjectMapper mapper = new ObjectMapper();
    EdgeDesiredState state = sample(7).withDigest();
    String json = mapper.writeValueAsString(state);
    EdgeDesiredState restored = mapper.readValue(json, EdgeDesiredState.class);
    assertEquals(state, restored);
    assertEquals(state.digest(), restored.digest());
  }
}
