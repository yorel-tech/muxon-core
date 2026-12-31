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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NetworkOperationEntity;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.repository.NetworkOperationRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.SubnetSpec;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import com.yorel.muxon.spi.queue.TaskEventMessage;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue.TaskEventTypes;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link NetworkTaskExecutor} with in-memory fakes: proxy repositories, recording queues,
 * and a scriptable {@link NetworkProvider}. No Spring, no database.
 */
class NetworkTaskExecutorTest {

  private final Map<UUID, SubnetEntity> subnets = new HashMap<>();
  private final List<NetworkOperationEntity> operations = new ArrayList<>();
  private final List<CommandMessage> sent = new ArrayList<>();
  private final List<UUID> completed = new ArrayList<>();
  private final Map<UUID, String> failed = new HashMap<>();
  private final List<EntityEventMessage> entityEvents = new ArrayList<>();
  private final List<TaskEventMessage> taskEvents = new ArrayList<>();
  private final AtomicReference<Function<SubnetSpec, CompletableFuture<String>>> createBehavior =
      new AtomicReference<>(spec -> CompletableFuture.completedFuture("handle-1"));
  private final AtomicReference<Function<String, CompletableFuture<Void>>> deleteBehavior =
      new AtomicReference<>(handle -> CompletableFuture.completedFuture(null));

  private NetworkTaskExecutor executor;

  @BeforeEach
  void setUp() {
    SubnetRepository subnetRepository =
        proxy(
            SubnetRepository.class,
            Map.of(
                "findById",
                args -> Optional.ofNullable(subnets.get(args[0])),
                "save",
                args -> {
                  SubnetEntity entity = (SubnetEntity) args[0];
                  subnets.put(entity.getId(), entity);
                  return entity;
                },
                "deleteById",
                args -> {
                  subnets.remove(args[0]);
                  return null;
                },
                "existsById",
                args -> subnets.containsKey(args[0])));
    NetworkOperationRepository operationRepository =
        proxy(
            NetworkOperationRepository.class,
            Map.of(
                "save",
                args -> {
                  operations.add((NetworkOperationEntity) args[0]);
                  return args[0];
                }));
    CommandQueue commandQueue =
        new CommandQueue() {
          @Override
          public UUID sendCommand(CommandMessage command) {
            sent.add(command);
            return UUID.randomUUID();
          }

          @Override
          public List<CommandMessage> pollCommands(EntityType entityType, int limit) {
            return List.of();
          }

          @Override
          public void markCompleted(CommandMessage command) {
            completed.add(command.id());
          }

          @Override
          public void completeWithPayload(CommandMessage command, Map<String, Object> payload) {
            completed.add(command.id());
          }

          @Override
          public void markFailed(CommandMessage command, String errorMessage) {
            failed.put(command.id(), errorMessage);
          }
        };
    EntityEventQueue entityEventQueue =
        new EntityEventQueue() {
          @Override
          public void publishEntityEvent(
              EntityType entityType,
              UUID entityId,
              String eventType,
              UUID taskId,
              Map<String, Object> payload) {
            entityEvents.add(
                EntityEventMessage.builder()
                    .entityType(entityType)
                    .entityId(entityId)
                    .eventType(eventType)
                    .taskId(taskId)
                    .payload(payload)
                    .source("test")
                    .build());
          }

          @Override
          public List<EntityEventMessage> pollEntityEvents(int limit) {
            return List.of();
          }

          @Override
          public void markProcessed(EntityEventMessage event) {}

          @Override
          public void markFailed(EntityEventMessage event, String error) {}
        };
    TaskEventQueue taskEventQueue =
        new TaskEventQueue() {
          @Override
          public void publishTaskEvent(UUID taskId, String eventType, Map<String, Object> payload) {
            taskEvents.add(
                TaskEventMessage.builder()
                    .taskId(taskId)
                    .eventType(eventType)
                    .payload(payload)
                    .source("test")
                    .build());
          }

          @Override
          public List<TaskEventMessage> pollTaskEvents(int limit) {
            return List.of();
          }

          @Override
          public void markProcessed(TaskEventMessage event) {}

          @Override
          public void markFailed(TaskEventMessage event, String error) {}
        };
    NetworkProvider fakeProvider =
        new NetworkProvider() {
          @Override
          public String id() {
            return "fake-network";
          }

          @Override
          public CompletableFuture<String> createSubnetSegment(SubnetSpec spec) {
            return createBehavior.get().apply(spec);
          }

          @Override
          public CompletableFuture<Void> deleteSubnetSegment(String providerHandle) {
            return deleteBehavior.get().apply(providerHandle);
          }

          @Override
          public CompletableFuture<Void> deleteUnfinishedSegment(SubnetSpec spec) {
            return deleteBehavior.get().apply("unfinished " + spec.subnetId());
          }

          @Override
          public CompletableFuture<ResolvedNicAttachment> resolveNicAttachment(
              NicAttachmentRef ref) {
            throw new UnsupportedOperationException("not needed here");
          }
        };
    executor =
        new NetworkTaskExecutor(
            subnetRepository,
            operationRepository,
            commandQueue,
            entityEventQueue,
            taskEventQueue,
            new TenantAwareNetworkProviderRegistry(),
            provider -> fakeProvider);
  }

  private SubnetEntity subnet(SubnetStatus status, String handle) {
    ProviderEntity provider = new ProviderEntity(UUID.randomUUID(), "pve");
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("https://pve:8006");
    provider.setCredentials(Map.of("apiToken", "t"));
    NodeClusterEntity cluster = new NodeClusterEntity("cluster");
    cluster.setProvider(provider);
    FabricNetworkEntity fabric = new FabricNetworkEntity();
    fabric.setId(UUID.randomUUID());
    fabric.setNodeCluster(cluster);
    fabric.setType(FabricNetworkType.VXLAN);
    fabric.setRole(FabricNetworkRole.TENANT_OVERLAY);
    fabric.setExternalId("zone1");
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setFabricNetwork(fabric);
    subnet.setName("web");
    subnet.setCidr("10.0.0.0/24");
    subnet.setGatewayIp("10.0.0.1");
    subnet.setDnsServers(List.of("10.0.0.2"));
    subnet.setStatus(status);
    subnet.setProviderHandle(handle);
    subnets.put(subnet.getId(), subnet);
    return subnet;
  }

  private CommandMessage command(String queueType, UUID subnetId, int attempt) {
    Map<String, Object> payload = new HashMap<>();
    payload.put(NetworkQueuePayloadKeys.SUBNET_ID, subnetId.toString());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, attempt);
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType(queueType)
        .entityType(EntityType.SUBNET)
        .entityId(subnetId)
        .payload(payload)
        .metadata(Map.of())
        .source("test")
        .actorType("SYSTEM")
        .actorService("test")
        .build();
  }

  private EntityEventMessage lastEntityEvent() {
    return entityEvents.get(entityEvents.size() - 1);
  }

  @Test
  void provisionSuccessActivatesSubnetAndEmitsEvents() {
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 1);

    executor.execute(cmd);

    assertEquals(SubnetStatus.ACTIVE, subnets.get(subnet.getId()).getStatus());
    assertEquals("handle-1", subnets.get(subnet.getId()).getProviderHandle());
    assertEquals(EntityEventTypes.SUBNET_PROVISIONED, lastEntityEvent().eventType());
    assertEquals(
        "handle-1", lastEntityEvent().payload().get(NetworkQueuePayloadKeys.PROVIDER_HANDLE));
    assertTrue(taskEvents.stream().anyMatch(e -> e.eventType().equals(TaskEventTypes.STARTED)));
    assertTrue(taskEvents.stream().anyMatch(e -> e.eventType().equals(TaskEventTypes.COMPLETED)));
    assertTrue(completed.contains(cmd.id()));
    assertEquals("SUCCEEDED", operations.get(operations.size() - 1).getStatus());
  }

  @Test
  void edgeCapacityFailureLeavesSubnetInactive() {
    executor.setEdgeAttachmentGate(
        spec -> {
          throw new IllegalStateException("edge NIC capacity exceeded");
        });
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 1);

    executor.execute(cmd);

    assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
    assertEquals(EntityEventTypes.SUBNET_PROVISIONING_FAILED, lastEntityEvent().eventType());
    assertTrue(failed.containsKey(cmd.id()));
  }

  @Test
  void provisionTerminalFailureMarksErrorAndDiagnostic() {
    createBehavior.set(
        spec ->
            CompletableFuture.failedFuture(
                new UnsupportedOperationException("segment type not supported by fake provider")));
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 1);

    executor.execute(cmd);

    assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
    assertEquals(EntityEventTypes.SUBNET_PROVISIONING_FAILED, lastEntityEvent().eventType());
    assertTrue(failed.containsKey(cmd.id()));
    assertTrue(sent.isEmpty());
    NetworkOperationEntity op = operations.get(operations.size() - 1);
    assertEquals("FAILED", op.getStatus());
    assertEquals("UNSUPPORTED", op.getErrorCategory());
  }

  @Test
  void aSubnetWithoutFabricOrProviderEndsInErrorWithAReason() {
    SubnetEntity noFabric = subnet(SubnetStatus.PENDING, null);
    noFabric.setFabricNetwork(null);
    SubnetEntity noProvider = subnet(SubnetStatus.PENDING, null);
    noProvider.setFabricNetwork(new FabricNetworkEntity());

    for (SubnetEntity subnet : List.of(noFabric, noProvider)) {
      CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 1);

      executor.execute(cmd);

      assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
      NetworkOperationEntity op = operations.get(operations.size() - 1);
      assertEquals("FAILED", op.getStatus());
      assertEquals("INVALID_CONFIGURATION", op.getErrorCategory());
      assertEquals(failed.get(cmd.id()), op.getErrorMessage());
    }
    assertEquals(2, operations.size());
  }

  @Test
  void provisionRetryableFailureReenqueuesAndStaysPending() {
    createBehavior.set(
        spec ->
            CompletableFuture.failedFuture(
                new ProxmoxApiException(ProxmoxApiException.Kind.SERVER_ERROR, 503, "boom")));
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 1);

    executor.execute(cmd);

    assertEquals(SubnetStatus.PENDING, subnets.get(subnet.getId()).getStatus());
    assertEquals(1, sent.size());
    assertEquals(2, sent.get(0).payload().get(NetworkQueuePayloadKeys.ATTEMPT));
    assertTrue(completed.contains(cmd.id()));
    assertTrue(entityEvents.isEmpty());
    assertEquals("RETRYING", operations.get(operations.size() - 1).getStatus());
  }

  @Test
  void alreadyActiveSubnetIsAdopted() {
    SubnetEntity subnet = subnet(SubnetStatus.ACTIVE, "existing-handle");
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, subnet.getId(), 3);

    executor.execute(cmd);

    assertTrue(completed.contains(cmd.id()));
    assertTrue(sent.isEmpty());
    assertTrue(entityEvents.isEmpty());
  }

  @Test
  void missingSubnetFailsCommand() {
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_PROVISION, UUID.randomUUID(), 1);

    executor.execute(cmd);

    assertTrue(failed.containsKey(cmd.id()));
  }

  @Test
  void deleteMissingSubnetIsIdempotent() {
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_DELETE, UUID.randomUUID(), 1);

    executor.execute(cmd);

    assertTrue(completed.contains(cmd.id()));
    assertTrue(entityEvents.isEmpty());
  }

  @Test
  void deleteWithoutHandleRemovesWhatTheFailedCreateLeftBehind() {
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, null);
    List<String> calls = new ArrayList<>();
    deleteBehavior.set(
        handle -> {
          calls.add(handle);
          return CompletableFuture.failedFuture(
              new ProxmoxApiException(ProxmoxApiException.Kind.SERVER_ERROR, 503, "boom"));
        });

    executor.execute(command(NetworkQueueCommands.SUBNET_DELETE, subnet.getId(), 1));

    assertEquals(List.of("unfinished " + subnet.getId()), calls);
    assertEquals(1, sent.size(), "the cleanup is tried again");
    assertTrue(entityEvents.isEmpty(), "the subnet is kept until the cleanup worked");

    deleteBehavior.set(handle -> CompletableFuture.completedFuture(null));
    executor.execute(command(NetworkQueueCommands.SUBNET_DELETE, subnet.getId(), 2));
    assertEquals(EntityEventTypes.SUBNET_DELETED, lastEntityEvent().eventType());
  }

  @Test
  void deleteWithoutHandleOrProviderSkipsProviderCall() {
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, null);
    subnet.setFabricNetwork(null);
    final boolean[] called = {false};
    deleteBehavior.set(
        handle -> {
          called[0] = true;
          return CompletableFuture.completedFuture(null);
        });
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_DELETE, subnet.getId(), 1);

    executor.execute(cmd);

    assertTrue(completed.contains(cmd.id()));
    assertTrue(!called[0]);
    assertEquals(EntityEventTypes.SUBNET_DELETED, lastEntityEvent().eventType());
  }

  @Test
  void deleteSuccessEmitsDeletedEvent() {
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, "handle-9");
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_DELETE, subnet.getId(), 1);

    executor.execute(cmd);

    assertEquals(EntityEventTypes.SUBNET_DELETED, lastEntityEvent().eventType());
    assertTrue(completed.contains(cmd.id()));
    assertEquals("SUCCEEDED", operations.get(operations.size() - 1).getStatus());
  }

  @Test
  void deleteTerminalFailureKeepsRowForRecovery() {
    deleteBehavior.set(
        handle ->
            CompletableFuture.failedFuture(
                new ProxmoxApiException(ProxmoxApiException.Kind.FORBIDDEN, 403, "denied")));
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, "handle-9");
    CommandMessage cmd = command(NetworkQueueCommands.SUBNET_DELETE, subnet.getId(), 1);

    executor.execute(cmd);

    assertTrue(subnets.containsKey(subnet.getId()));
    assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
    assertEquals(EntityEventTypes.SUBNET_DELETION_FAILED, lastEntityEvent().eventType());
    assertTrue(failed.containsKey(cmd.id()));
  }

  @Test
  void unknownQueueTypeFailsClosed() {
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);
    CommandMessage cmd =
        CommandMessage.builder()
            .id(UUID.randomUUID())
            .queueType("NOPE_COMMAND")
            .entityType(EntityType.SUBNET)
            .entityId(subnet.getId())
            .payload(Map.of())
            .metadata(Map.of())
            .source("test")
            .build();

    executor.execute(cmd);

    assertTrue(failed.containsKey(cmd.id()));
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, Map<String, Function<Object[], Object>> handlers) {
    return (T)
        Proxy.newProxyInstance(
            NetworkTaskExecutorTest.class.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> {
              if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                  case "toString" -> "FakeProxy(" + type.getSimpleName() + ")";
                  case "hashCode" -> System.identityHashCode(proxy);
                  case "equals" -> proxy == args[0];
                  default -> throw new UnsupportedOperationException(method.getName());
                };
              }
              Function<Object[], Object> handler = handlers.get(method.getName());
              if (handler == null) {
                throw new UnsupportedOperationException("unstubbed: " + method.getName());
              }
              return handler.apply(args == null ? new Object[0] : args);
            });
  }
}
