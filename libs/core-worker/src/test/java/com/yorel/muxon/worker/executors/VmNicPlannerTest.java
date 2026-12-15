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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Ordered multi-NIC resolution: one failure prevents the rest, and the payload keeps policy ids.
 */
class VmNicPlannerTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final UUID first = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private final UUID second = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private final UUID group = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

  @Test
  void specOrderAndPoliciesSurviveSerialization() {
    String spec =
        "{\"network\":{\"nics\":["
            + "{\"subnetId\":\""
            + first
            + "\",\"securityGroupIds\":[\""
            + group
            + "\"]},"
            + "{\"subnetId\":\""
            + second
            + "\"}"
            + "]}}";
    var intents = VmNicPlanner.readIntents(mapper.readTree(spec), null);
    assertEquals(List.of(first, second), intents.stream().map(i -> i.subnetId()).toList());

    AtomicInteger calls = new AtomicInteger();
    List<ResolvedNicAttachment> resolved =
        VmNicPlanner.resolveAll(
            intents,
            "pve1",
            id -> List.of("pve1", "pve2"),
            id -> {
              calls.incrementAndGet();
              return id.equals(first)
                  ? ResolvedNicAttachment.vnet("mx4f7k2q")
                  : ResolvedNicAttachment.taggedBridge("vmbr0", 120);
            });

    String json = mapper.writeValueAsString(VmNicPlanner.payloads(resolved));
    int vnetAt = json.indexOf("virtio,bridge=mx4f7k2q,firewall=1");
    int vlanAt = json.indexOf("virtio,bridge=vmbr0,tag=120,firewall=1");
    assertTrue(vnetAt >= 0 && vlanAt > vnetAt);
    assertTrue(json.indexOf(group.toString()) >= 0 && json.indexOf(group.toString()) < vlanAt);
    assertEquals(2, calls.get());
  }

  @Test
  void unresolvedNicPreventsLaterResolution() {
    AtomicInteger calls = new AtomicInteger();
    var intents =
        List.of(
            new VmNicPlanner.NicIntent(first, List.of()),
            new VmNicPlanner.NicIntent(second, List.of()));
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                VmNicPlanner.resolveAll(
                    intents,
                    "pve1",
                    id -> List.of("pve1"),
                    id -> {
                      calls.incrementAndGet();
                      if (id.equals(first)) {
                        throw new IllegalStateException("subnet " + id + " is not active");
                      }
                      return ResolvedNicAttachment.vnet("should-not-run");
                    }));
    assertTrue(failure.getMessage().contains("not active"));
    assertEquals(1, calls.get());
  }

  @Test
  void nodeOutsideTheFabricIsRejectedBeforeResolve() {
    AtomicInteger calls = new AtomicInteger();
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                VmNicPlanner.resolveAll(
                    List.of(new VmNicPlanner.NicIntent(first, List.of())),
                    "pve9",
                    id -> List.of("pve1"),
                    id -> {
                      calls.incrementAndGet();
                      return ResolvedNicAttachment.vnet("mx");
                    }));
    assertTrue(failure.getMessage().contains("pve9"));
    assertEquals(0, calls.get());
  }
}
