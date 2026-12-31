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
package com.yorel.muxon.db.repository;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.QueueStatus;
import com.yorel.muxon.db.model.QueueEntryEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Repository for queue entry operations */
@Repository
public interface QueueEntryRepository extends JpaRepository<QueueEntryEntity, UUID> {

  String CLAIM =
      "UPDATE orchestrator_queue SET status = 'PROCESSING', claim_id = :claimId,"
          + " claimed_until = clock_timestamp() + make_interval(secs => :seconds),"
          + " processed_at = clock_timestamp()"
          + " WHERE id = ANY(ARRAY(SELECT q.id FROM orchestrator_queue q"
          + " WHERE q.queue_category = CAST(:category AS queue_category) AND q.status = 'PENDING'";

  String FIRST_OF_ITS_KEY =
      "(q.ordering_key IS NULL OR NOT EXISTS (SELECT 1 FROM orchestrator_queue earlier"
          + " WHERE earlier.queue_category = q.queue_category"
          + " AND earlier.ordering_key = q.ordering_key AND earlier.seq < q.seq"
          + " AND earlier.status IN ('PENDING', 'PROCESSING')))";

  String LOCK = " ORDER BY q.seq LIMIT :limit FOR UPDATE SKIP LOCKED))";

  /** Keeps the checkpoint, which the next attempt needs. */
  String RELEASE =
      "UPDATE orchestrator_queue SET status = 'PENDING', claim_id = NULL, claimed_until = NULL,"
          + " processed_at = NULL, error_message = NULL ";

  /** Find pending entries for processing */
  @Query("SELECT q FROM QueueEntryEntity q WHERE q.status = 'PENDING' ORDER BY q.createdAt ASC")
  Page<QueueEntryEntity> findPendingEntries(Pageable pageable);

  /** Find entries by entity type and queue type */
  @Query(
      "SELECT q FROM QueueEntryEntity q WHERE q.entityType = :entityType AND q.queueType = :queueType ORDER BY q.createdAt ASC")
  Page<QueueEntryEntity> findByEntityTypeAndQueueType(
      @Param("entityType") String entityType,
      @Param("queueType") String queueType,
      Pageable pageable);

  /** Find entries by correlation ID */
  @Query(
      "SELECT q FROM QueueEntryEntity q WHERE q.correlationId = :correlationId ORDER BY q.createdAt ASC")
  List<QueueEntryEntity> findByCorrelationId(@Param("correlationId") String correlationId);

  /** Minimal status/error projection for timeout diagnostics. */
  @Query(
      "SELECT q.status AS status, q.errorMessage AS errorMessage FROM QueueEntryEntity q WHERE q.id = :id")
  Optional<QueueStatusErrorProjection> findStatusAndErrorById(@Param("id") UUID id);

  /** Find entries by entity ID */
  @Query("SELECT q FROM QueueEntryEntity q WHERE q.entityId = :entityId ORDER BY q.createdAt ASC")
  List<QueueEntryEntity> findByEntityId(@Param("entityId") UUID entityId);

  /** Count pending entries */
  @Query("SELECT COUNT(q) FROM QueueEntryEntity q WHERE q.status = 'PENDING'")
  long countPendingEntries();

  /** Find old pending entries (for stall detection) */
  @Query(
      "SELECT q FROM QueueEntryEntity q WHERE q.status = 'PENDING' AND q.createdAt < :cutoff ORDER BY q.createdAt ASC")
  List<QueueEntryEntity> findStalePendingEntries(@Param("cutoff") Instant cutoff);

  long countPendingByEntityType(EntityType entityType);

  long countProcessingByEntityType(EntityType entityType);

  /** Poll for pending entries by entity type */
  @Query(
      "SELECT q FROM QueueEntryEntity q WHERE q.entityType = :entityType AND q.status = 'PENDING' ORDER BY q.createdAt ASC")
  List<QueueEntryEntity> poll(
      @Param("entityType") EntityType entityType,
      @Param("queueType") String queueType,
      @Param("limit") int limit);

  /**
   * Fail all pending queue rows for a given entity and command type (e.g. supersede stale work).
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @Query(
      "UPDATE QueueEntryEntity q SET q.status = 'FAILED', q.errorMessage = :errorMessage,"
          + " q.processedAt = :now, q.updatedAt = :now WHERE q.entityId = :entityId"
          + " AND q.queueType = :queueType AND q.status = 'PENDING'")
  int failPendingByEntityIdAndQueueType(
      @Param("entityId") UUID entityId,
      @Param("queueType") String queueType,
      @Param("errorMessage") String errorMessage,
      @Param("now") Instant now);

  /**
   * Claims the oldest pending commands of an entity type that no earlier open command with the same
   * ordering key holds back. Rows that another copy is claiming are skipped. Read the claimed rows
   * with {@link #findByClaimIdOrderBySeqAsc}.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      nativeQuery = true,
      value =
          CLAIM
              + " AND q.entity_type = CAST(:entityType AS entity_type)"
              + " AND "
              + FIRST_OF_ITS_KEY
              + LOCK)
  int claimCommands(
      @Param("category") String category,
      @Param("entityType") String entityType,
      @Param("claimId") UUID claimId,
      @Param("seconds") long seconds,
      @Param("limit") int limit);

  /** Like {@link #claimCommands}, for all entity types. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(nativeQuery = true, value = CLAIM + " AND " + FIRST_OF_ITS_KEY + LOCK)
  int claimEvents(
      @Param("category") String category,
      @Param("claimId") UUID claimId,
      @Param("seconds") long seconds,
      @Param("limit") int limit);

  List<QueueEntryEntity> findByClaimIdOrderBySeqAsc(UUID claimId);

  /** The entry, locked, if it is still worked on under this claim. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT q FROM QueueEntryEntity q WHERE q.id = :id AND q.claimId = :claimId"
          + " AND q.status = 'PROCESSING'")
  Optional<QueueEntryEntity> findClaimedForUpdate(
      @Param("id") UUID id, @Param("claimId") UUID claimId);

  /** Ends an entry if it is still worked on under this claim. */
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE QueueEntryEntity q SET q.status = :status, q.errorMessage = :errorMessage,"
          + " q.claimId = null, q.claimedUntil = null, q.checkpoint = null,"
          + " q.processedAt = :now, q.updatedAt = :now"
          + " WHERE q.id = :id AND q.claimId = :claimId AND q.status = 'PROCESSING'")
  int end(
      @Param("id") UUID id,
      @Param("claimId") UUID claimId,
      @Param("status") QueueStatus status,
      @Param("errorMessage") String errorMessage,
      @Param("now") Instant now);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      nativeQuery = true,
      value =
          "UPDATE orchestrator_queue"
              + " SET claimed_until = clock_timestamp() + make_interval(secs => :seconds)"
              + " WHERE id = :id AND claim_id = :claimId AND status = 'PROCESSING'")
  int renewClaim(
      @Param("id") UUID id, @Param("claimId") UUID claimId, @Param("seconds") long seconds);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      nativeQuery = true,
      value = RELEASE + "WHERE id = :id AND claim_id = :claimId AND status = 'PROCESSING'")
  int releaseClaim(@Param("id") UUID id, @Param("claimId") UUID claimId);

  @Query(
      nativeQuery = true,
      value =
          "SELECT count(*) FROM orchestrator_queue"
              + " WHERE status = 'PROCESSING' AND claimed_until < clock_timestamp()")
  int countExpiredClaims();

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      nativeQuery = true,
      value = RELEASE + "WHERE status = 'PROCESSING' AND claimed_until < clock_timestamp()")
  int releaseExpiredClaims();

  interface QueueStatusErrorProjection {
    QueueStatus getStatus();

    String getErrorMessage();
  }
}
