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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class InstallMonitorTest {

  private final VmProvider provider = mock(VmProvider.class);
  private final EntityEventQueue events = mock(EntityEventQueue.class);
  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
  private final ExclusiveWork work = ExclusiveWork.withinProcess();
  private final UUID vmId = UUID.randomUUID();

  @AfterEach
  void stop() {
    scheduler.shutdownNow();
  }

  @Test
  void confirmsAnInstallOnTheFirstAgentAnswer() {
    when(provider.queryGuestAgent("101"))
        .thenReturn(
            CompletableFuture.completedFuture(
                new GuestAgentInfo(List.of("10.0.0.5"), "pve1", null, true)));

    monitor().installing(Duration.ofMinutes(5)).start();

    assertPhase("COMPLETE");
  }

  @Test
  void waitsForAnAddressAfterTheAgentFirstAnswers() {
    when(provider.queryGuestAgent("101"))
        .thenReturn(answer(List.of()), answer(List.of("fe80::1")), answer(List.of("10.0.0.5")));

    monitor().installing(Duration.ofMinutes(5)).start();

    assertPhase("COMPLETE");
    verify(events)
        .publishEntityEvent(
            eq(EntityType.VM),
            eq(vmId),
            eq(EntityEventQueue.EntityEventTypes.VM_CUSTOMIZATION_COMPLETE),
            any(),
            argThat(payload -> List.of("10.0.0.5").equals(payload.get("ip_addresses"))));
  }

  @Test
  void confirmsAnInstallThatNeverGetsAnAddress() {
    when(provider.queryGuestAgent("101")).thenReturn(answer(List.of()));

    monitor().installing(Duration.ofMinutes(5), Duration.ZERO).start();

    assertPhase("COMPLETE");
  }

  @Test
  void reportsAnInstallWithoutAnAgentAsUnconfirmed() {
    monitor().installing(Duration.ZERO).start();

    assertPhase("UNCONFIRMED");
  }

  @Test
  void oneWorkerWatchesAVm() {
    assertTrue(monitor().installing(Duration.ofMinutes(5)).start());

    assertFalse(monitor().installing(Duration.ofMinutes(5)).start());
  }

  @Test
  void theSeedIsRemovedBeforeTheEndIsReported() {
    monitor().installing(Duration.ZERO).start();

    assertPhase("UNCONFIRMED");
    var order = inOrder(provider, events);
    order.verify(provider).detachCustomizationSeed("101", "/seeds/x.iso");
    order
        .verify(events)
        .publishEntityEvent(
            eq(EntityType.VM),
            eq(vmId),
            eq(EntityEventQueue.EntityEventTypes.VM_CUSTOMIZATION_COMPLETE),
            any(),
            any());
  }

  private static CompletableFuture<GuestAgentInfo> answer(List<String> addresses) {
    return CompletableFuture.completedFuture(new GuestAgentInfo(addresses, "pve1", null, true));
  }

  private void assertPhase(String phase) {
    verify(events, timeout(5000))
        .publishEntityEvent(
            eq(EntityType.VM),
            eq(vmId),
            eq(EntityEventQueue.EntityEventTypes.VM_CUSTOMIZATION_COMPLETE),
            any(),
            argThat(payload -> phase.equals(payload.get("customizationPhase"))));
    verify(provider, timeout(5000)).detachCustomizationSeed("101", "/seeds/x.iso");
  }

  private GuestCustomizationMonitor monitor() {
    return new GuestCustomizationMonitor(
        vmId,
        "101",
        "/seeds/x.iso",
        null,
        false,
        provider,
        events,
        new ObjectMapper(),
        scheduler,
        work,
        Duration.ofSeconds(1),
        Duration.ofMinutes(5));
  }
}
