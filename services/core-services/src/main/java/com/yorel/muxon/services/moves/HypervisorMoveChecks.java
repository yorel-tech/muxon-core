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
package com.yorel.muxon.services.moves;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Answer;
import com.yorel.muxon.spi.queue.MoveCheckPayload.MovingVm;
import com.yorel.muxon.spi.queue.MoveCheckPayload.Question;
import com.yorel.muxon.spi.queue.ProviderQueueCommands;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Asks the hypervisor of a datacenter, through a worker, what keeps VMs from moving. */
@Component
public class HypervisorMoveChecks {

  private static final Duration POLL = Duration.ofMillis(200);

  private record Row(String status, String payload, String error) {}

  private final CommandQueue queue;
  private final DatacenterRepository datacenters;
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final Duration patience;

  HypervisorMoveChecks(
      CommandQueue queue,
      DatacenterRepository datacenters,
      JdbcTemplate db,
      ObjectMapper json,
      @Value("${muxon.moves.check-timeout-seconds:45}") long timeoutSeconds) {
    this.queue = queue;
    this.datacenters = datacenters;
    this.db = db;
    this.json = json;
    this.patience = Duration.ofSeconds(timeoutSeconds);
  }

  /**
   * Must not run in a transaction, because the worker would never see the question.
   *
   * @return the answers by VM
   * @throws IllegalStateException if there is no answer
   */
  public Map<UUID, VmMoveCheck> ask(UUID datacenterId, List<VmEntity> vms, List<NodeEntity> nodes) {
    if (vms.isEmpty()) {
      return Map.of();
    }
    UUID providerId =
        datacenters
            .findByIdWithNodeClusterAndProvider(datacenterId)
            .orElseThrow(() -> new EntityNotFoundException("Datacenter not found: " + datacenterId))
            .getNodeCluster()
            .getProvider()
            .getId();
    Question question =
        new Question(
            vms.stream()
                .map(vm -> new MovingVm(vm.getId(), vm.getExternalId(), vm.getNodeId()))
                .toList(),
            nodes.stream().map(HypervisorMoveChecks::named).toList());
    UUID id =
        queue.sendCommand(
            CommandMessage.builder()
                .queueType(ProviderQueueCommands.MOVE_CHECK)
                .entityType(EntityType.PROVIDER)
                .entityId(providerId)
                .payload(question.toPayload())
                .source("core-services")
                .actorType("SYSTEM")
                .createdAt(Instant.now())
                .build());
    return Answer.of(answer(id)).checks();
  }

  private static VmMoveNode named(NodeEntity node) {
    String external = node.getExternalId();
    return new VmMoveNode(
        node.getId(), external == null || external.isBlank() ? node.getName() : external);
  }

  private Map<String, Object> answer(UUID id) {
    Instant deadline = Instant.now().plus(patience);
    while (Instant.now().isBefore(deadline)) {
      Row row =
          db
              .query(
                  "SELECT status::text, payload::text, error_message FROM orchestrator_queue"
                      + " WHERE id = ?",
                  (found, i) -> new Row(found.getString(1), found.getString(2), found.getString(3)),
                  id)
              .stream()
              .findFirst()
              .orElseThrow(() -> new IllegalStateException("The question is gone"));
      if ("COMPLETED".equals(row.status())) {
        return json.readValue(row.payload(), new TypeReference<Map<String, Object>>() {});
      }
      if ("FAILED".equals(row.status())) {
        throw new IllegalStateException("The hypervisor could not be asked: " + row.error());
      }
      try {
        Thread.sleep(POLL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while asking the hypervisor", e);
      }
    }
    throw new IllegalStateException(
        "The hypervisor did not answer within " + patience.toSeconds() + " seconds. Try again.");
  }
}
