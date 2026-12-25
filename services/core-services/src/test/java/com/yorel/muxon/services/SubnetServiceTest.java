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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.SubnetRbacRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VpcRepository;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Drives {@link SubnetService} with in-memory fakes. No Spring context, no database; transaction
 * semantics are exercised through a real {@link TransactionSynchronizationManager}.
 */
class SubnetServiceTest {

  private final Map<UUID, SubnetEntity> subnets = new HashMap<>();
  private final List<CommandMessage> sent = new ArrayList<>();
  private final Map<UUID, VpcEntity> vpcs = new HashMap<>();
  private final Map<UUID, DatacenterEntity> datacenters = new HashMap<>();

  private boolean vmsAttached;
  private List<FabricNetworkEntity> overlays = List.of();

  private SubnetService service;

  @BeforeEach
  void setUp() throws Exception {
    SubnetRepository subnetRepository =
        proxy(
            SubnetRepository.class,
            Map.of(
                "findById",
                args -> Optional.ofNullable(subnets.get(args[0])),
                "save",
                args -> {
                  SubnetEntity entity = (SubnetEntity) args[0];
                  if (entity.getId() == null) {
                    entity.setId(UUID.randomUUID());
                  }
                  subnets.put(entity.getId(), entity);
                  return entity;
                },
                "existsOverlappingCidrInVpc",
                args -> false));
    VpcRepository vpcRepository =
        proxy(
            VpcRepository.class,
            Map.of("findById", args -> Optional.ofNullable(vpcs.get(args[0]))));
    DatacenterRepository datacenterRepository =
        proxy(
            DatacenterRepository.class,
            Map.of("findById", args -> Optional.ofNullable(datacenters.get(args[0]))));
    SubnetRbacRepository rbacRepository =
        proxy(SubnetRbacRepository.class, Map.of("save", args -> args[0]));
    VmRepository vmRepository =
        proxy(
            VmRepository.class,
            Map.of(
                "existsBySubnetIdAndStatusNot",
                args -> vmsAttached && args[1] == VmStatus.DELETED));
    FabricNetworksService fabrics =
        new FabricNetworksService() {
          @Override
          public List<FabricNetworkEntity> findActiveTenantOverlayNetworks(UUID datacenterId) {
            return overlays;
          }
        };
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
          public void markCompleted(UUID commandId) {}

          @Override
          public void completeWithPayload(UUID commandId, Map<String, Object> payload) {}

          @Override
          public void markFailed(UUID commandId, String errorMessage) {}
        };
    service = new SubnetService();
    inject("subnetRepository", subnetRepository);
    inject("vpcRepository", vpcRepository);
    inject("datacenterRepository", datacenterRepository);
    inject("fabricNetworkRepository", null);
    inject("subnetRbacRepository", rbacRepository);
    inject("vmRepository", vmRepository);
    inject("fabricNetworksService", fabrics);
    inject(
        "commandSender",
        new AfterCommitCommandSender(commandQueue, mock(PlatformTransactionManager.class)));
  }

  @AfterEach
  void tearDown() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private void inject(String field, Object value) throws Exception {
    Field f = SubnetService.class.getDeclaredField(field);
    f.setAccessible(true);
    f.set(service, value);
  }

  private UUID seedVpc(String vpcCidr) {
    TenantEntity tenant = new TenantEntity();
    tenant.setId(UUID.randomUUID());
    VpcEntity vpc = new VpcEntity();
    vpc.setId(UUID.randomUUID());
    vpc.setTenant(tenant);
    vpc.setCidr(vpcCidr);
    vpcs.put(vpc.getId(), vpc);
    DatacenterEntity dc = new DatacenterEntity(UUID.randomUUID(), "dc-1");
    datacenters.put(dc.getId(), dc);
    return vpc.getId();
  }

  private FabricNetworkEntity overlay(UUID providerId) {
    ProviderEntity provider = new ProviderEntity(providerId, "pve");
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("https://pve:8006");
    NodeClusterEntity cluster = new NodeClusterEntity("cluster");
    cluster.setProvider(provider);
    FabricNetworkEntity fabric = new FabricNetworkEntity();
    fabric.setId(UUID.randomUUID());
    fabric.setNodeCluster(cluster);
    fabric.setType(FabricNetworkType.VXLAN);
    fabric.setRole(FabricNetworkRole.TENANT_OVERLAY);
    fabric.setExternalId("zone1");
    return fabric;
  }

  @Test
  void buildProvisionCommandCarriesSubnetAttemptAndFabricRefs() {
    UUID subnetId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    UUID providerId = UUID.randomUUID();

    CommandMessage cmd = SubnetService.buildProvisionCommand(subnetId, fabricId, providerId);

    assertEquals(NetworkQueueCommands.SUBNET_PROVISION, cmd.queueType());
    assertEquals(EntityType.SUBNET, cmd.entityType());
    assertEquals(subnetId, cmd.entityId());
    assertEquals(subnetId.toString(), cmd.payload().get(NetworkQueuePayloadKeys.SUBNET_ID));
    assertEquals(1, cmd.payload().get(NetworkQueuePayloadKeys.ATTEMPT));
    assertEquals(fabricId.toString(), cmd.payload().get(NetworkQueuePayloadKeys.FABRIC_NETWORK_ID));
    assertEquals(providerId.toString(), cmd.payload().get(NetworkQueuePayloadKeys.PROVIDER_ID));
  }

  @Test
  void buildDeleteCommandTargetsSubnetDelete() {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());

    CommandMessage cmd = SubnetService.buildDeleteCommand(subnet);

    assertEquals(NetworkQueueCommands.SUBNET_DELETE, cmd.queueType());
    assertEquals(EntityType.SUBNET, cmd.entityType());
    assertEquals(subnet.getId(), cmd.entityId());
    assertEquals(1, cmd.payload().get(NetworkQueuePayloadKeys.ATTEMPT));
  }

  @Test
  void createSavesPendingAndEnqueuesProvision() {
    UUID vpcId = seedVpc("10.0.0.0/16");
    UUID tenantId = vpcs.get(vpcId).getTenant().getId();
    UUID dcId = datacenters.keySet().iterator().next();
    overlays = List.of(overlay(UUID.randomUUID()));

    SubnetEntity created =
        service.create(
            tenantId,
            vpcId,
            "web",
            "10.0.1.0/24",
            dcId,
            "10.0.1.1",
            List.of("10.0.1.2"),
            false,
            "az-1");

    assertEquals(SubnetStatus.PENDING, created.getStatus());
    assertEquals(1, sent.size());
    CommandMessage cmd = sent.get(0);
    assertEquals(NetworkQueueCommands.SUBNET_PROVISION, cmd.queueType());
    assertEquals(created.getId().toString(), cmd.payload().get(NetworkQueuePayloadKeys.SUBNET_ID));
  }

  @Test
  void createDefersEnqueueUntilCommitAndSkipsItOnRollback() {
    UUID vpcId = seedVpc("10.0.0.0/16");
    UUID tenantId = vpcs.get(vpcId).getTenant().getId();
    UUID dcId = datacenters.keySet().iterator().next();
    TransactionSynchronizationManager.initSynchronization();
    try {
      service.create(
          tenantId, vpcId, "web", "10.0.1.0/24", dcId, "10.0.1.1", List.of(), false, "az-1");
      // Transaction still open: nothing may hit the queue yet.
      assertTrue(sent.isEmpty());
      List<TransactionSynchronization> syncs =
          new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
      assertEquals(1, syncs.size());

      // Rollback path: only afterCompletion fires — the command must never enqueue.
      syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
      assertTrue(sent.isEmpty());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void createEnqueuesOnCommit() {
    UUID vpcId = seedVpc("10.0.0.0/16");
    UUID tenantId = vpcs.get(vpcId).getTenant().getId();
    UUID dcId = datacenters.keySet().iterator().next();
    TransactionSynchronizationManager.initSynchronization();
    try {
      service.create(
          tenantId, vpcId, "web", "10.0.1.0/24", dcId, "10.0.1.1", List.of(), false, "az-1");
      assertTrue(sent.isEmpty());
      new ArrayList<>(TransactionSynchronizationManager.getSynchronizations())
          .forEach(TransactionSynchronization::afterCommit);
      assertEquals(1, sent.size());
      assertEquals(NetworkQueueCommands.SUBNET_PROVISION, sent.get(0).queueType());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void deleteRejectsSubnetsWithVms() {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setStatus(SubnetStatus.ACTIVE);
    subnets.put(subnet.getId(), subnet);
    vmsAttached = true;

    assertThrows(IllegalStateException.class, () -> service.delete(subnet.getId()));
    assertEquals(SubnetStatus.ACTIVE, subnets.get(subnet.getId()).getStatus());
    assertTrue(sent.isEmpty());
  }

  @Test
  void repeatedDeleteWhileDeletingIsIdempotent() {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setStatus(SubnetStatus.DELETING);
    subnets.put(subnet.getId(), subnet);

    service.delete(subnet.getId());

    assertTrue(sent.isEmpty());
  }

  @Test
  void deleteMarksDeletingEnqueuesCleanupAndKeepsRow() {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setStatus(SubnetStatus.ACTIVE);
    subnets.put(subnet.getId(), subnet);

    service.delete(subnet.getId());

    assertEquals(SubnetStatus.DELETING, subnets.get(subnet.getId()).getStatus());
    assertEquals(1, sent.size());
    assertEquals(NetworkQueueCommands.SUBNET_DELETE, sent.get(0).queueType());
    // Control-plane state stays until the worker confirms provider cleanup.
    assertTrue(subnets.containsKey(subnet.getId()));
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, Map<String, Function<Object[], Object>> handlers) {
    return (T)
        Proxy.newProxyInstance(
            SubnetServiceTest.class.getClassLoader(),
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
