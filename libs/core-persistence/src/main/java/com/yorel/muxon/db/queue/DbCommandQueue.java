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
package com.yorel.muxon.db.queue;

import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.ClaimLostException;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed implementation of CommandQueue. Uses the orchestrator_queue table and centralizes
 * PENDING → PROCESSING → COMPLETED/FAILED transitions.
 *
 * <p>Each claim has an ID and ends after the claim timeout unless it is renewed. A command can only
 * be changed under its current claim, so a worker that was cut off cannot overwrite the result of
 * the one that took over. {@link #markCompleted}, {@link #markFailed} and {@link
 * #completeWithPayload} join the caller's transaction: what the worker reports about the command is
 * stored together with its end.
 */
public class DbCommandQueue implements CommandQueue {

  private final QueueEntryRepository repository;
  private final QueueClaims claims;

  public DbCommandQueue(QueueEntryRepository repository, Duration claimTimeout) {
    this.repository = repository;
    this.claims = new QueueClaims(repository, claimTimeout);
  }

  @Override
  public boolean joinsTransactions() {
    return true;
  }

  @Override
  @Transactional
  public UUID sendCommand(CommandMessage command) {
    QueueEntryEntity entry = QueueEntryMapper.toQueueEntry(command);
    QueueEntryEntity saved = repository.save(entry);
    return saved.getId();
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<CommandMessage> pollCommands(EntityType entityType, int limit) {
    return claims.commands(entityType, limit).stream()
        .map(QueueEntryMapper::toCommandMessage)
        .toList();
  }

  @Override
  @Transactional
  public void markCompleted(CommandMessage command) {
    claims.end(command.id(), command.claimId(), QueueStatus.COMPLETED, null);
  }

  @Override
  @Transactional
  public void completeWithPayload(CommandMessage command, Map<String, Object> payload) {
    QueueEntryEntity entry = claimed(command);
    Instant now = Instant.now();
    // All on the entity. Hibernate can write its payload once more at the end of the caller's
    // transaction, and would take back a status that only a query has changed.
    entry.setPayload(payload);
    entry.setStatus(QueueStatus.COMPLETED);
    entry.setErrorMessage(null);
    entry.setClaimId(null);
    entry.setClaimedUntil(null);
    entry.setCheckpoint(null);
    entry.setProcessedAt(now);
    entry.setUpdatedAt(now);
  }

  @Override
  @Transactional
  public void markFailed(CommandMessage command, String errorMessage) {
    claims.end(command.id(), command.claimId(), QueueStatus.FAILED, errorMessage);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean renewClaim(CommandMessage command) {
    return claims.renew(command.id(), command.claimId());
  }

  @Override
  @Transactional
  public void requireClaim(CommandMessage command) {
    claimed(command);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void saveCheckpoint(CommandMessage command, Map<String, Object> state) {
    claimed(command).setCheckpoint(state);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void releaseClaim(CommandMessage command) {
    repository.releaseClaim(command.id(), command.claimId());
  }

  @Override
  @Transactional(readOnly = true)
  public int countExpiredClaims() {
    return repository.countExpiredClaims();
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int releaseExpiredClaims() {
    return repository.releaseExpiredClaims();
  }

  private QueueEntryEntity claimed(CommandMessage command) {
    return repository
        .findClaimedForUpdate(command.id(), command.claimId())
        .orElseThrow(() -> new ClaimLostException(command.id()));
  }
}
