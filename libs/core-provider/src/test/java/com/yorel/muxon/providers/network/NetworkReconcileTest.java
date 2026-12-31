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

import com.yorel.muxon.providers.network.NetworkReconcileScheduler.Trigger;
import com.yorel.muxon.providers.network.NetworkReconciler.Action;
import com.yorel.muxon.providers.network.NetworkReconciler.Decision;
import com.yorel.muxon.providers.network.NetworkReconciler.Desired;
import com.yorel.muxon.providers.network.NetworkReconciler.Observed;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class NetworkReconcileTest {

  private static final UUID PROVIDER = UUID.fromString("11111111-1111-1111-1111-111111111111");

  @Test
  void schedulerLockRejectsAConcurrentProviderRun() throws Exception {
    NetworkReconcileScheduler scheduler =
        new NetworkReconcileScheduler(ExclusiveWork.withinProcess());
    CountDownLatch inside = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean first = new AtomicBoolean();
    Thread held =
        new Thread(
            () ->
                first.set(
                    scheduler.run(
                        PROVIDER,
                        Trigger.STARTUP,
                        () -> {
                          inside.countDown();
                          await(release);
                        })));
    held.start();
    inside.await();
    assertFalse(scheduler.run(PROVIDER, Trigger.PERIODIC, () -> {}));
    release.countDown();
    held.join();
    assertTrue(first.get());
    assertTrue(scheduler.run(PROVIDER, Trigger.POST_INVENTORY, () -> {}));
    assertTrue(scheduler.run(PROVIDER, Trigger.ON_DEMAND, () -> {}));
  }

  @Test
  void missingOwnedRuleIsRepairedAndUnownedCollisionIsLeft() {
    List<Decision> decisions =
        NetworkReconciler.plan(
            List.of(
                new Desired("FIREWALL", "sg-web", "muxon:sg-web", "accept 443", true),
                new Desired("SDN_SEGMENT", "vnet-a", "muxon:vnet-a", "tag=120", true),
                new Desired("VM_NIC", "net1", "muxon:vm-1", "bridge=vmbr0", false),
                new Desired("EDGE_GENERATION", "vpc-1", "muxon:edge", "generation=4", true),
                new Desired("NODE_VISIBILITY", "node-2", "muxon:node-2", "vnet-a", true)),
            List.of(
                new Observed("SDN_SEGMENT", "vnet-a", "operator", "tag=1"),
                new Observed("VM_NIC", "net1", "muxon:vm-1", "bridge=vmbr1"),
                new Observed("EDGE_GENERATION", "vpc-1", "muxon:edge", "generation=4")));
    assertEquals(Action.REPAIR, action(decisions, "FIREWALL"));
    assertEquals(Action.REPAIR, action(decisions, "NODE_VISIBILITY"));
    assertEquals(Action.LEAVE, action(decisions, "SDN_SEGMENT"));
    assertEquals("UNOWNED_COLLISION", category(decisions, "SDN_SEGMENT"));
    assertEquals(Action.REPORT, action(decisions, "VM_NIC"));
    assertEquals("INCOMPATIBLE_DRIFT", category(decisions, "VM_NIC"));
    assertTrue(decisions.stream().noneMatch(decision -> "EDGE_GENERATION".equals(decision.kind())));
  }

  @Test
  void telemetryKeepsIdsAndDropsSecrets() {
    NetworkTelemetry telemetry = new NetworkTelemetry();
    UUID provider = PROVIDER;
    NetworkTelemetry.Sample sample =
        telemetry.record(
            "sdn_apply_duration_ms",
            provider,
            "subnet-1",
            "SDN_APPLY_FAILED",
            1200,
            "task failed password=hunter2 PVEAPIToken=secret-token");
    String line = NetworkTelemetry.logLine(sample);
    assertTrue(line.contains(provider.toString()));
    assertTrue(line.contains("subnet-1"));
    assertTrue(line.contains("SDN_APPLY_FAILED"));
    assertTrue(line.contains("sdn_apply_duration_ms"));
    assertFalse(line.contains("hunter2"));
    assertFalse(line.contains("secret-token"));
    telemetry.record("vlan_used", provider, "pool", "VLAN_EXHAUSTED", 400, "ok");
    telemetry.record("edge_generation", provider, "edge-1", "EDGE_OUTAGE", 4, "ok");
    telemetry.record("edge_capacity", provider, "edge-1", "EDGE_OUTAGE", 3, "ok");
    telemetry.record("task_failure", provider, "subnet-1", "SDN_APPLY_FAILED", 1, "ok");
    telemetry.record("drift", provider, "sg-web", "FIREWALL_DRIFT", 1, "ok");
    telemetry.record("provider_latency_ms", provider, "pve", "OK", 40, "ok");
    assertEquals(7, telemetry.samples().size());
  }

  @Test
  void tenantAuthoritiesCannotReadProviderDiagnostics() {
    assertFalse(NetworkDiagnosticsAccess.allowed(Set.of("TENANT_ADMIN")));
    assertFalse(NetworkDiagnosticsAccess.allowed(Set.of()));
    assertTrue(NetworkDiagnosticsAccess.allowed(Set.of("SYSTEM_SETTINGS")));
  }

  @Test
  void runbooksPointAtDiagnostics() throws Exception {
    // Gradle runs tests from the module directory; look upward for the repository's dev-docs.
    Path doc = null;
    for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
      Path candidate = dir.resolve("dev-docs/providers/network-reconciliation-runbooks.md");
      if (Files.exists(candidate)) {
        doc = candidate;
        break;
      }
    }
    assertTrue(doc != null, "network-reconciliation-runbooks.md not found above the module");
    String text = Files.readString(doc);
    assertTrue(text.contains("/api/v1/providers/{providerId}/network-operations"));
    assertTrue(text.contains("SYSTEM_SETTINGS"));
    assertTrue(text.contains("SDN_APPLY_FAILED"));
    assertTrue(text.contains("VLAN_EXHAUSTED"));
    assertTrue(text.contains(NetworkQueueCommands.EDGE_STATE_RECONCILE));
    assertTrue(text.contains("UNAVAILABLE"));
    assertTrue(text.contains("has no active edge node"));
    assertTrue(text.contains("FIREWALL_DRIFT"));
    assertTrue(text.contains("UNOWNED_COLLISION"));
    assertTrue(text.contains("nft flush ruleset"));
  }

  private static Action action(List<Decision> decisions, String kind) {
    return decisions.stream()
        .filter(decision -> kind.equals(decision.kind()))
        .findFirst()
        .orElseThrow()
        .action();
  }

  private static String category(List<Decision> decisions, String kind) {
    return decisions.stream()
        .filter(decision -> kind.equals(decision.kind()))
        .findFirst()
        .orElseThrow()
        .category();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
