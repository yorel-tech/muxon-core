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
package com.yorel.muxon.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import com.yorel.muxon.worker.executors.ContentTaskExecutor;
import com.yorel.muxon.worker.executors.NetworkTaskExecutor;
import com.yorel.muxon.worker.executors.ProviderTaskExecutor;
import com.yorel.muxon.worker.executors.VmTaskExecutor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Verifies {@link TaskRouter} dispatches SUBNET commands to the network executor. */
class TaskRouterTest {

  @Test
  void subnetCommandsRouteToNetworkExecutor() throws Exception {
    RecordingNetworkExecutor network = new RecordingNetworkExecutor();
    TaskRouter router =
        router(
            new VmTaskExecutor(), new ProviderTaskExecutor(), new ContentTaskExecutor(), network);
    router.route(
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType("SUBNET_PROVISION")
            .entityType(EntityType.SUBNET)
            .entityId(UUID.randomUUID())
            .payload(Map.of())
            .metadata(Map.of())
            .build());
    assertEquals(1, network.seen.size());
  }

  @Test
  void otherEntitiesStillRouteToLegacyExecutors() throws Exception {
    RecordingVmExecutor vms = new RecordingVmExecutor();
    RecordingProviderExecutor providers = new RecordingProviderExecutor();
    RecordingContentExecutor contents = new RecordingContentExecutor();
    TaskRouter router = router(vms, providers, contents, new RecordingNetworkExecutor());
    router.route(
        CommandMessage.builder()
            .entityType(EntityType.VM)
            .entityId(UUID.randomUUID())
            .payload(Map.of())
            .metadata(Map.of())
            .build());
    router.route(
        CommandMessage.builder()
            .entityType(EntityType.PROVIDER)
            .entityId(UUID.randomUUID())
            .payload(Map.of())
            .metadata(Map.of())
            .build());
    router.route(
        CommandMessage.builder()
            .entityType(EntityType.CONTENT_LIBRARY)
            .entityId(UUID.randomUUID())
            .payload(Map.of())
            .metadata(Map.of())
            .build());
    assertEquals(1, vms.seen.size());
    assertEquals(1, providers.seen.size());
    assertEquals(1, contents.seen.size());
  }

  @Test
  void contentCopyCommandsQueuedOnTheProviderRouteToContentExecutor() throws Exception {
    RecordingProviderExecutor providers = new RecordingProviderExecutor();
    RecordingContentExecutor contents = new RecordingContentExecutor();
    TaskRouter router =
        router(new RecordingVmExecutor(), providers, contents, new RecordingNetworkExecutor());
    for (String queueType :
        List.of(
            ProviderQueueCommands.CONTENT_DATACENTER_REPLICATE,
            ProviderQueueCommands.CONTENT_DATACENTER_CLEANUP)) {
      router.route(
          CommandMessage.builder()
              .queueType(queueType)
              .entityType(EntityType.PROVIDER)
              .entityId(UUID.randomUUID())
              .payload(Map.of())
              .metadata(Map.of())
              .build());
    }
    assertEquals(2, contents.seen.size());
    assertEquals(0, providers.seen.size());
  }

  private static TaskRouter router(
      VmTaskExecutor vms,
      ProviderTaskExecutor providers,
      ContentTaskExecutor contents,
      NetworkTaskExecutor network)
      throws Exception {
    TaskRouter router = new TaskRouter();
    inject(router, "vmTaskExecutor", vms);
    inject(router, "providerTaskExecutor", providers);
    inject(router, "contentTaskExecutor", contents);
    inject(router, "networkTaskExecutor", network);
    return router;
  }

  private static void inject(TaskRouter router, String field, Object value) throws Exception {
    Field f = TaskRouter.class.getDeclaredField(field);
    f.setAccessible(true);
    f.set(router, value);
  }

  static final class RecordingNetworkExecutor extends NetworkTaskExecutor {
    final List<CommandMessage> seen = new ArrayList<>();

    RecordingNetworkExecutor() {
      super(null, null, null, null, null, null, (NetworkTaskExecutor.NetworkProviderResolver) null);
    }

    @Override
    public void execute(CommandMessage command) {
      seen.add(command);
    }
  }

  static final class RecordingVmExecutor extends VmTaskExecutor {
    final List<CommandMessage> seen = new ArrayList<>();

    @Override
    public void execute(CommandMessage command) {
      seen.add(command);
    }
  }

  static final class RecordingProviderExecutor extends ProviderTaskExecutor {
    final List<CommandMessage> seen = new ArrayList<>();

    @Override
    public void execute(CommandMessage command) {
      seen.add(command);
    }
  }

  static final class RecordingContentExecutor extends ContentTaskExecutor {
    final List<CommandMessage> seen = new ArrayList<>();

    @Override
    public void execute(CommandMessage command) {
      seen.add(command);
    }
  }
}
