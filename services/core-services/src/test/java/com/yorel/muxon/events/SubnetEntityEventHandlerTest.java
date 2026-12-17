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
package com.yorel.muxon.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.model.SubnetRbacEntity;
import com.yorel.muxon.db.repository.SubnetRbacRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Drives {@link SubnetEntityEventHandler} with in-memory fakes. No Spring, no database. */
class SubnetEntityEventHandlerTest {

  private final Map<UUID, SubnetEntity> subnets = new HashMap<>();
  private final List<SubnetRbacEntity> rbac = new ArrayList<>();

  private SubnetEntityEventHandler handler;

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
    SubnetRbacRepository rbacRepository =
        proxy(
            SubnetRbacRepository.class,
            Map.of(
                "findBySubnetId",
                args ->
                    rbac.stream()
                        .filter(b -> b.getSubnet() != null && args[0].equals(b.getSubnet().getId()))
                        .toList(),
                "deleteAll",
                args -> {
                  if (args[0] instanceof Iterable<?> doomed) {
                    doomed.forEach(o -> rbac.remove(o));
                  }
                  return null;
                },
                "save",
                args -> {
                  rbac.add((SubnetRbacEntity) args[0]);
                  return args[0];
                }));
    handler = new SubnetEntityEventHandler(subnetRepository, rbacRepository);
  }

  private SubnetEntity subnet(SubnetStatus status, String handle) {
    SubnetEntity subnet = new SubnetEntity();
    subnet.setId(UUID.randomUUID());
    subnet.setName("web");
    subnet.setCidr("10.0.0.0/24");
    subnet.setStatus(status);
    subnet.setProviderHandle(handle);
    subnets.put(subnet.getId(), subnet);
    return subnet;
  }

  private EntityEventMessage event(UUID subnetId, String type, Map<String, Object> payload) {
    return EntityEventMessage.builder()
        .id(UUID.randomUUID())
        .entityType(EntityType.SUBNET)
        .entityId(subnetId)
        .eventType(type)
        .taskId(UUID.randomUUID())
        .payload(payload)
        .source("test")
        .build();
  }

  @Test
  void provisionedActivatesSubnetWithHandle() {
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);

    handler.onProvisioned(
        event(
            subnet.getId(),
            EntityEventTypes.SUBNET_PROVISIONED,
            Map.of(NetworkQueuePayloadKeys.PROVIDER_HANDLE, "vnet-1")));

    assertEquals(SubnetStatus.ACTIVE, subnets.get(subnet.getId()).getStatus());
    assertEquals("vnet-1", subnets.get(subnet.getId()).getProviderHandle());
  }

  @Test
  void provisionedOnMissingRowIsNoOp() {
    handler.onProvisioned(
        event(
            UUID.randomUUID(),
            EntityEventTypes.SUBNET_PROVISIONED,
            Map.of(NetworkQueuePayloadKeys.PROVIDER_HANDLE, "vnet-1")));

    assertTrue(subnets.isEmpty());
  }

  @Test
  void provisioningFailedMarksError() {
    SubnetEntity subnet = subnet(SubnetStatus.PENDING, null);

    handler.onProvisioningFailed(
        event(
            subnet.getId(),
            EntityEventTypes.SUBNET_PROVISIONING_FAILED,
            Map.of(
                NetworkQueuePayloadKeys.ERROR_CATEGORY, "PERMISSION_DENIED",
                NetworkQueuePayloadKeys.ERROR_MESSAGE, "denied")));

    assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
  }

  @Test
  void deletedRemovesRowAndRbacBindings() {
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, "vnet-1");
    SubnetRbacEntity binding = new SubnetRbacEntity();
    binding.setSubnet(subnet);
    rbac.add(binding);

    handler.onDeleted(event(subnet.getId(), EntityEventTypes.SUBNET_DELETED, Map.of()));

    assertFalse(subnets.containsKey(subnet.getId()));
    assertTrue(rbac.isEmpty());
  }

  @Test
  void deletedOnMissingRowIsNoOp() {
    handler.onDeleted(event(UUID.randomUUID(), EntityEventTypes.SUBNET_DELETED, Map.of()));

    assertTrue(subnets.isEmpty());
  }

  @Test
  void deletionFailedKeepsRowAsError() {
    SubnetEntity subnet = subnet(SubnetStatus.DELETING, "vnet-1");

    handler.onDeletionFailed(
        event(
            subnet.getId(),
            EntityEventTypes.SUBNET_DELETION_FAILED,
            Map.of(NetworkQueuePayloadKeys.ERROR_MESSAGE, "boom")));

    assertTrue(subnets.containsKey(subnet.getId()));
    assertEquals(SubnetStatus.ERROR, subnets.get(subnet.getId()).getStatus());
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, Map<String, Function<Object[], Object>> handlers) {
    return (T)
        Proxy.newProxyInstance(
            SubnetEntityEventHandlerTest.class.getClassLoader(),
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
