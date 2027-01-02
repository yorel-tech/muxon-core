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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.FabricNetworkConfig;
import com.yorel.muxon.providers.network.FabricNetworkConfigCodec;
import com.yorel.muxon.providers.network.ManagedZone;
import com.yorel.muxon.providers.network.ManagedZoneSpec;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.providers.proxmox.ProxmoxNetworkProvider;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.executors.NetworkTaskExecutor.NetworkProviderResolver;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates, adjusts and deletes the zones that Muxon manages for provider networks.
 *
 * <p>Each step has a transaction of its own, so that the record says that a zone is Muxon's before
 * the zone exists.
 */
@Service
public class FabricNetworkExecutor {

  private static final Logger logger = LoggerFactory.getLogger(FabricNetworkExecutor.class);

  private static final long TIMEOUT_MINUTES = 30;

  private final FabricNetworkRepository networks;
  private final SubnetRepository subnets;
  private final CommandQueue commands;
  private final TransactionTemplate transaction;
  private final NetworkProviderResolver providers;

  @Autowired
  public FabricNetworkExecutor(
      FabricNetworkRepository networks,
      SubnetRepository subnets,
      CommandQueue commands,
      PlatformTransactionManager transactions,
      TenantAwareNetworkProviderRegistry registry,
      ExclusiveWork exclusiveWork) {
    this(
        networks,
        subnets,
        commands,
        transactions,
        provider ->
            registry.getNetworkProvider(
                provider.getId(),
                () ->
                    new ProxmoxNetworkProvider(
                        provider.getEndpoint(),
                        provider.getConnectionCredentials(),
                        exclusiveWork)));
  }

  FabricNetworkExecutor(
      FabricNetworkRepository networks,
      SubnetRepository subnets,
      CommandQueue commands,
      PlatformTransactionManager transactions,
      NetworkProviderResolver providers) {
    this.networks = networks;
    this.subnets = subnets;
    this.commands = commands;
    this.transaction = new TransactionTemplate(transactions);
    this.providers = providers;
  }

  public void execute(CommandMessage command) {
    boolean delete = NetworkQueueCommands.FABRIC_DELETE.equals(command.queueType());
    if (!delete && !NetworkQueueCommands.FABRIC_PROVISION.equals(command.queueType())) {
      commands.markFailed(command, "Unknown command for a provider network");
      return;
    }
    FabricNetworkEntity network =
        command.entityId() == null
            ? null
            : networks.findWithProviderById(command.entityId()).orElse(null);
    if (network == null || !network.isManagedZone() || network.isDeleting() != delete) {
      // Deleted, or changed since the command was sent.
      commands.markCompleted(command);
      return;
    }
    try {
      if (delete) {
        delete(command, network);
      } else {
        provision(command, network);
      }
    } catch (Exception e) {
      Interruptions.rethrow(e);
      failed(command, network.getId(), e);
    }
  }

  private void provision(CommandMessage command, FabricNetworkEntity network) throws Exception {
    UUID id = network.getId();
    ManagedZone zone =
        providers
            .resolve(provider(network))
            .ensureManagedZone(
                spec(network), () -> change(id, current -> current.setZoneClaimed(true)))
            .get(TIMEOUT_MINUTES, TimeUnit.MINUTES);
    transaction.executeWithoutResult(
        status -> {
          change(
              id,
              current -> {
                current.setZoneMtu(zone.mtu());
                current.setZonePeers(zone.peers());
                current.setLastError(null);
                if (!current.isDeleting()) {
                  current.setStatus(FabricNetworkStatus.ACTIVE);
                }
              });
          commands.markCompleted(command);
        });
    logger.info("Zone {} has the peers {}", zone.zoneId(), zone.peers());
  }

  private void delete(CommandMessage command, FabricNetworkEntity network) throws Exception {
    UUID id = network.getId();
    long used = subnets.countByFabricNetworkId(id);
    if (used > 0) {
      // Added while the deletion was requested.
      transaction.executeWithoutResult(
          status -> {
            String reason = "Not deleted, because " + used + " subnet(s) use this network";
            change(
                id,
                current -> {
                  current.setDeleting(false);
                  current.setStatus(FabricNetworkStatus.ACTIVE);
                  current.setLastError(reason);
                });
            commands.markFailed(command, reason);
          });
      return;
    }
    NetworkProvider provider = providers.resolve(provider(network));
    provider.deleteManagedZone(spec(network)).get(TIMEOUT_MINUTES, TimeUnit.MINUTES);
    transaction.executeWithoutResult(
        status -> {
          networks.deleteById(id);
          commands.markCompleted(command);
        });
    logger.info("Deleted provider network {} with its zone {}", id, network.getExternalId());
  }

  private void failed(CommandMessage command, UUID id, Exception e) {
    int attempt = attempt(command);
    boolean periodic = Boolean.TRUE.equals(command.payload().get(NetworkQueuePayloadKeys.PERIODIC));
    NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(e, attempt);
    logger.warn(
        "{} failed for provider network {}, attempt {}: {}",
        command.queueType(),
        id,
        attempt,
        decision.redactedMessage());
    transaction.executeWithoutResult(
        status -> {
          change(id, current -> current.setLastError(decision.redactedMessage()));
          if (!decision.retryable() || periodic) {
            commands.markFailed(command, decision.redactedMessage());
            return;
          }
          commands.sendCommand(again(command, attempt + 1, decision));
          commands.markCompleted(command);
        });
  }

  private static CommandMessage again(
      CommandMessage command, int attempt, NetworkRetryPolicy.Decision decision) {
    Map<String, Object> payload = new HashMap<>(command.payload());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, attempt);
    Map<String, String> metadata = new HashMap<>(command.metadata());
    metadata.put("retryAfterSeconds", String.valueOf(decision.delaySeconds()));
    metadata.put("retryCategory", decision.category());
    return CommandMessage.builder()
        .queueType(command.queueType())
        .entityType(EntityType.FABRIC_NETWORK)
        .entityId(command.entityId())
        .payload(payload)
        .metadata(metadata)
        .source(command.source())
        .actorType(command.actorType())
        .actorUserId(command.actorUserId())
        .actorService("core-worker")
        .correlationId(command.correlationId())
        .createdAt(Instant.now())
        .build();
  }

  private static int attempt(CommandMessage command) {
    return command.payload().get(NetworkQueuePayloadKeys.ATTEMPT) instanceof Number number
        ? Math.max(1, number.intValue())
        : 1;
  }

  /** Changes the record as it is now, and not as it was when the command began. */
  private void change(UUID id, Consumer<FabricNetworkEntity> change) {
    transaction.executeWithoutResult(
        status ->
            networks
                .findByIdForUpdate(id)
                .ifPresent(
                    current -> {
                      change.accept(current);
                      networks.save(current);
                    }));
  }

  private static ProviderEntity provider(FabricNetworkEntity network) {
    return network.getNodeCluster().getProvider();
  }

  private static ManagedZoneSpec spec(FabricNetworkEntity network) {
    if (!(FabricNetworkConfigCodec.parse(network.getConfig())
        instanceof FabricNetworkConfig.Sdn sdn)) {
      throw new IllegalStateException("the provider network does not use SDN");
    }
    return new ManagedZoneSpec(
        network.getId(),
        network.getExternalId(),
        sdn.underlayBridge(),
        sdn.mtu(),
        network.isZoneClaimed(),
        network.getZoneMtu(),
        network.getZonePeers());
  }
}
