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

import com.yorel.muxon.api.enums.QueueCategory;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.QueueEntryEntity;
import com.yorel.muxon.db.repository.QueueEntryRepository;
import com.yorel.muxon.spi.queue.ClaimLostException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Claiming and ending queue entries. Must be called within a transaction. */
final class QueueClaims {

  private final QueueEntryRepository repository;
  private final Duration timeout;

  QueueClaims(QueueEntryRepository repository, Duration timeout) {
    this.repository = repository;
    this.timeout = timeout;
  }

  List<QueueEntryEntity> commands(EntityType entityType, int limit) {
    UUID claimId = UUID.randomUUID();
    int claimed =
        repository.claimCommands(
            QueueCategory.COMMAND.name(), entityType.name(), claimId, timeout.toSeconds(), limit);
    return claimed == 0 ? List.of() : repository.findByClaimIdOrderBySeqAsc(claimId);
  }

  List<QueueEntryEntity> events(QueueCategory category, int limit) {
    UUID claimId = UUID.randomUUID();
    int claimed = repository.claimEvents(category.name(), claimId, timeout.toSeconds(), limit);
    return claimed == 0 ? List.of() : repository.findByClaimIdOrderBySeqAsc(claimId);
  }

  boolean renew(UUID entryId, UUID claimId) {
    return repository.renewClaim(entryId, claimId, timeout.toSeconds()) == 1;
  }

  void end(UUID entryId, UUID claimId, QueueStatus status, String errorMessage) {
    if (repository.end(entryId, claimId, status, errorMessage, Instant.now()) == 0) {
      throw new ClaimLostException(entryId);
    }
  }
}
