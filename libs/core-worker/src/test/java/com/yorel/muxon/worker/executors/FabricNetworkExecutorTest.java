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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import com.yorel.muxon.db.model.NodeClusterEntity;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.ManagedZone;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

class FabricNetworkExecutorTest {

  private final FabricNetworkRepository networks = mock(FabricNetworkRepository.class);
  private final SubnetRepository subnets = mock(SubnetRepository.class);
  private final CommandQueue queue = mock(CommandQueue.class);
  private final NetworkProvider provider = mock(NetworkProvider.class);
  private final FabricNetworkEntity network = new FabricNetworkEntity();
  private final FabricNetworkExecutor executor =
      new FabricNetworkExecutor(
          networks, subnets, queue, mock(PlatformTransactionManager.class), entity -> provider);

  @BeforeEach
  void setUp() {
    network.setId(UUID.randomUUID());
    network.setNodeCluster(new NodeClusterEntity("cluster"));
    network.setExternalId("mxabc234");
    network.setManagedZone(true);
    network.setStatus(FabricNetworkStatus.INACTIVE);
    network.setConfig(
        "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneType\":\"vxlan\","
            + "\"zoneId\":\"mxabc234\",\"underlayBridge\":\"vmbr0\",\"manageZone\":true}");
    when(networks.findWithProviderById(network.getId())).thenReturn(Optional.of(network));
    when(networks.findByIdForUpdate(network.getId())).thenReturn(Optional.of(network));
  }

  private CommandMessage command(String type, int attempt, boolean periodic) {
    return CommandMessage.builder()
        .id(UUID.randomUUID())
        .queueType(type)
        .entityType(EntityType.FABRIC_NETWORK)
        .entityId(network.getId())
        .payload(
            Map.of(
                NetworkQueuePayloadKeys.ATTEMPT,
                attempt,
                NetworkQueuePayloadKeys.PERIODIC,
                periodic))
        .metadata(Map.of())
        .source("test")
        .build();
  }

  private void zoneFails(ProviderErrorCategory category) {
    when(provider.ensureManagedZone(any(), any()))
        .thenReturn(
            CompletableFuture.failedFuture(new NetworkProviderException(category, "no luck")));
  }

  @Test
  void theClaimIsStoredBeforeTheZoneIsCreated() {
    when(provider.ensureManagedZone(any(), any()))
        .thenAnswer(
            call -> {
              assertFalse(network.isZoneClaimed());
              call.<Runnable>getArgument(1).run();
              assertTrue(network.isZoneClaimed());
              return CompletableFuture.completedFuture(
                  new ManagedZone("mxabc234", 1450, Map.of("pve1", "10.0.0.1")));
            });
    CommandMessage command = command(NetworkQueueCommands.FABRIC_PROVISION, 1, false);

    executor.execute(command);

    assertEquals(FabricNetworkStatus.ACTIVE, network.getStatus());
    assertEquals(1450, network.getZoneMtu());
    assertNull(network.getLastError());
    verify(queue).markCompleted(command);
  }

  @Test
  void aTemporaryFailureIsTriedAgain() {
    zoneFails(ProviderErrorCategory.UNAVAILABLE);

    executor.execute(command(NetworkQueueCommands.FABRIC_PROVISION, 1, false));

    ArgumentCaptor<CommandMessage> again = ArgumentCaptor.forClass(CommandMessage.class);
    verify(queue).sendCommand(again.capture());
    assertEquals(2, again.getValue().payload().get(NetworkQueuePayloadKeys.ATTEMPT));
    assertEquals("5", again.getValue().metadata().get("retryAfterSeconds"));
    assertEquals("no luck", network.getLastError());
  }

  @Test
  void aPeriodicRunIsNotTriedAgainAndKeepsTheNetworkUsable() {
    network.setStatus(FabricNetworkStatus.ACTIVE);
    zoneFails(ProviderErrorCategory.UNAVAILABLE);
    CommandMessage command = command(NetworkQueueCommands.FABRIC_PROVISION, 1, true);

    executor.execute(command);

    verify(queue, never()).sendCommand(any());
    verify(queue).markFailed(eq(command), anyString());
    assertEquals(FabricNetworkStatus.ACTIVE, network.getStatus());
    assertEquals("no luck", network.getLastError());
  }

  @Test
  void aConflictIsNotTriedAgain() {
    zoneFails(ProviderErrorCategory.CONFLICT);

    executor.execute(command(NetworkQueueCommands.FABRIC_PROVISION, 1, false));

    verify(queue, never()).sendCommand(any());
  }

  @Test
  void aNetworkThatIsBeingDeletedIsNotCreatedAgain() {
    network.setDeleting(true);
    CommandMessage command = command(NetworkQueueCommands.FABRIC_PROVISION, 1, true);

    executor.execute(command);

    verify(provider, never()).ensureManagedZone(any(), any());
    verify(queue).markCompleted(command);
  }

  @Test
  void aSubnetThatWasAddedMeanwhileKeepsTheNetwork() {
    network.setDeleting(true);
    when(subnets.countByFabricNetworkId(network.getId())).thenReturn(1L);

    executor.execute(command(NetworkQueueCommands.FABRIC_DELETE, 1, false));

    verify(provider, never()).deleteManagedZone(any());
    verify(networks, never()).deleteById(any());
    assertFalse(network.isDeleting());
    assertEquals(FabricNetworkStatus.ACTIVE, network.getStatus());
  }

  @Test
  void theRecordGoesAfterTheZone() {
    network.setDeleting(true);
    when(provider.deleteManagedZone(any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new NetworkProviderException(ProviderErrorCategory.UNAVAILABLE, "down")))
        .thenReturn(CompletableFuture.completedFuture(null));

    executor.execute(command(NetworkQueueCommands.FABRIC_DELETE, 1, false));
    verify(networks, never()).deleteById(any());
    assertEquals("down", network.getLastError());

    executor.execute(command(NetworkQueueCommands.FABRIC_DELETE, 2, false));
    verify(networks).deleteById(network.getId());
  }
}
