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
package com.yorel.muxon.orch.worker;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.worker.TaskRouter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

class UnifiedTaskPollerTest {

  private final CommandQueue queue = mock(CommandQueue.class);
  private final TaskRouter router = mock(TaskRouter.class);
  private final ClaimedCommands claimed = new ClaimedCommands(queue, 120, 5);
  private final UnifiedTaskPoller poller = new UnifiedTaskPoller(120);
  private final VmCommandSlots vmCommands = new VmCommandSlots(2);
  private final CountDownLatch uploadMayEnd = new CountDownLatch(1);

  private final CommandMessage upload = command(ProviderQueueCommands.CONTENT_DATACENTER_REPLICATE);
  private final CommandMessage sync = command(ProviderQueueCommands.INVENTORY_SYNC);

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(poller, "commandQueue", queue);
    ReflectionTestUtils.setField(poller, "taskRouter", router);
    ReflectionTestUtils.setField(poller, "claimedCommands", claimed);
    ReflectionTestUtils.setField(poller, "vmCommands", vmCommands);
    ReflectionTestUtils.setField(poller, "pollBatchSize", 10);
    when(queue.pollCommands(any(), anyInt())).thenReturn(List.of());
    when(queue.pollCommands(eq(EntityType.PROVIDER), anyInt())).thenReturn(List.of(upload, sync));
    doAnswer(call -> uploadMayEnd.await(10, TimeUnit.SECONDS)).when(router).route(upload);
  }

  @AfterEach
  void tearDown() {
    uploadMayEnd.countDown();
    claimed.close();
    vmCommands.stop();
  }

  @Test
  @Timeout(5)
  void anUploadDoesNotHoldUpOtherCommands() {
    poller.pollAllQueues();

    verify(router).route(sync);
    assertTrue(uploadMayEnd.getCount() > 0, "the upload is still running");
  }

  @Test
  void aRunningUploadKeepsItsClaimAndAFinishedCommandDoesNot() {
    poller.pollAllQueues();
    verify(router, timeout(2000)).route(upload);

    claimed.renew();

    verify(queue).renewClaim(upload);
    verify(queue, never()).renewClaim(sync);
  }

  @Test
  void aTypeThatNobodyPollsStopsTheStart() {
    when(router.routableTypes()).thenReturn(Set.of(EntityType.VM, EntityType.PLUGIN_RESOURCE));
    poller.requireAllTypesPolled();

    when(router.routableTypes()).thenReturn(Set.of(EntityType.VM, EntityType.NODE));
    assertThrows(IllegalStateException.class, poller::requireAllTypesPolled);
  }

  @Test
  void edgeCommandsOfVpcsAreClaimed() {
    poller.pollAllQueues();
    verify(queue).pollCommands(eq(EntityType.VPC), anyInt());
  }

  @Test
  void aCleanupWaitsForTheUploadBeforeIt() {
    CommandMessage cleanup = command(ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP);
    when(queue.pollCommands(eq(EntityType.PROVIDER), anyInt()))
        .thenReturn(List.of(upload, cleanup, sync));

    poller.pollAllQueues();
    verify(router).route(sync);
    verify(router, never()).route(cleanup);

    uploadMayEnd.countDown();
    verify(router, timeout(2000)).route(cleanup);
  }

  @Test
  @Timeout(5)
  void vmCommandsRunSideBySideAndTheNextOneIsTakenAsSoonAsASlotFrees() throws Exception {
    CommandMessage first = vmCommand(UUID.randomUUID());
    CommandMessage second = vmCommand(UUID.randomUUID());
    CommandMessage third = vmCommand(UUID.randomUUID());
    CountDownLatch bothRunning = new CountDownLatch(2);
    CountDownLatch firstMayEnd = new CountDownLatch(1);
    when(queue.pollCommands(eq(EntityType.VM), eq(2))).thenReturn(List.of(first, second));
    when(queue.pollCommands(eq(EntityType.VM), eq(1))).thenReturn(List.of(third), List.of());
    doAnswer(
            call -> {
              bothRunning.countDown();
              return firstMayEnd.await(10, TimeUnit.SECONDS);
            })
        .when(router)
        .route(first);
    doAnswer(
            call -> {
              bothRunning.countDown();
              return uploadMayEnd.await(10, TimeUnit.SECONDS);
            })
        .when(router)
        .route(second);

    poller.pollAllQueues();
    assertTrue(bothRunning.await(2, TimeUnit.SECONDS), "both run at once");
    verify(router, never()).route(third);

    firstMayEnd.countDown();
    verify(router, timeout(2000)).route(third);
  }

  private static CommandMessage vmCommand(UUID vmId) {
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType("VM_CREATE_COMMAND")
        .entityType(EntityType.VM)
        .entityId(vmId)
        .payload(Map.of())
        .metadata(Map.of())
        .build();
  }

  private static CommandMessage command(String queueType) {
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType(queueType)
        .entityType(EntityType.PROVIDER)
        .entityId(UUID.randomUUID())
        .payload(Map.of())
        .metadata(Map.of())
        .build();
  }
}
