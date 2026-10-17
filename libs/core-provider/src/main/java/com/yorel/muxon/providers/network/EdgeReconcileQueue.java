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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.NetworkQueueCommands;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One in-flight {@code EDGE_STATE_RECONCILE} command per VPC. A second mutation before flush does
 * not enqueue another command. The agent then coalesces duplicate deliveries onto one generation.
 */
public final class EdgeReconcileQueue {

  private final Set<UUID> pending = new LinkedHashSet<>();

  public static CommandMessage command(UUID vpcId) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put(NetworkQueuePayloadKeys.VPC_ID, vpcId.toString());
    payload.put(NetworkQueuePayloadKeys.ATTEMPT, 1);
    return CommandMessage.builder()
        .queueType(NetworkQueueCommands.EDGE_STATE_RECONCILE)
        .entityType(EntityType.VPC)
        .entityId(vpcId)
        .payload(payload)
        .metadata(Map.of())
        .source("core-services")
        .actorType("SYSTEM")
        .actorService("edge-reconcile")
        .createdAt(Instant.now())
        .build();
  }

  /** Returns false when this VPC already has a command waiting to be sent. */
  public synchronized boolean offer(UUID vpcId) {
    if (vpcId == null) {
      throw new IllegalArgumentException("vpcId is required");
    }
    return pending.add(vpcId);
  }

  public synchronized void complete(UUID vpcId) {
    pending.remove(vpcId);
  }
}
