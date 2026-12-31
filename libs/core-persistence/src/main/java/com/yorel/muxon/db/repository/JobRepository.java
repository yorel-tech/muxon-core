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
import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.db.model.JobEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/** Repository for Job entity. */
@Repository
public interface JobRepository extends JpaRepository<JobEntity, UUID> {

  /** Matches jobs whose target is a VM, content library or content item of {@code :tenantId}. */
  String TARGET_BELONGS_TO_TENANT =
      "(j.targetEntityId IN (SELECT v.id FROM VmEntity v WHERE v.tenantDatacenterGrantId IN "
          + "(SELECT g.id FROM TenantDatacenterGrantEntity g WHERE g.tenant.id = :tenantId)) "
          + "OR j.targetEntityId IN "
          + "(SELECT l.id FROM ContentLibraryEntity l WHERE l.tenantId = :tenantId) "
          + "OR j.targetEntityId IN (SELECT i.id FROM ContentItemEntity i WHERE i.libraryId IN "
          + "(SELECT cl.id FROM ContentLibraryEntity cl WHERE cl.tenantId = :tenantId)))";

  /** Find a job and lock its row, so that a status change cannot overwrite a concurrent one */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT j FROM JobEntity j WHERE j.id = :id")
  Optional<JobEntity> findByIdForUpdate(@Param("id") UUID id);

  /** Whether someone cancelled the job. Always asks the database, never a loaded entity. */
  @Query(
      "SELECT COUNT(j) > 0 FROM JobEntity j WHERE j.id = :id "
          + "AND (j.status = 'CANCELLED' OR j.cancellationRequested = true)")
  boolean isCancelled(@Param("id") UUID id);

  /** Find jobs on a tenant's resources */
  @Query("SELECT j FROM JobEntity j WHERE " + TARGET_BELONGS_TO_TENANT)
  Page<JobEntity> findByTenantId(@Param("tenantId") UUID tenantId, Pageable pageable);

  /** Find a job by ID if it is on one of the tenant's resources */
  @Query("SELECT j FROM JobEntity j WHERE j.id = :jobId AND " + TARGET_BELONGS_TO_TENANT)
  Optional<JobEntity> findByIdAndTenantId(
      @Param("jobId") UUID jobId, @Param("tenantId") UUID tenantId);

  /** Find jobs on a tenant's resources by status */
  @Query("SELECT j FROM JobEntity j WHERE j.status = :status AND " + TARGET_BELONGS_TO_TENANT)
  Page<JobEntity> findByTenantIdAndStatus(
      @Param("tenantId") UUID tenantId, @Param("status") JobStatus status, Pageable pageable);

  /** Find jobs on one of a tenant's resources; finds none if the resource is not the tenant's */
  @Query(
      "SELECT j FROM JobEntity j WHERE j.targetEntityId = :entityId AND "
          + TARGET_BELONGS_TO_TENANT)
  Page<JobEntity> findByTenantIdAndTargetEntityId(
      @Param("tenantId") UUID tenantId, @Param("entityId") UUID entityId, Pageable pageable);

  /** Find jobs on one of a tenant's resources by status */
  @Query(
      "SELECT j FROM JobEntity j WHERE j.targetEntityId = :entityId AND j.status = :status AND "
          + TARGET_BELONGS_TO_TENANT)
  Page<JobEntity> findByTenantIdAndTargetEntityIdAndStatus(
      @Param("tenantId") UUID tenantId,
      @Param("entityId") UUID entityId,
      @Param("status") JobStatus status,
      Pageable pageable);

  /** Find jobs on these entities in any of the given states, oldest first */
  List<JobEntity> findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
      Collection<UUID> entityIds, Collection<JobStatus> statuses);

  /** Find jobs by target entity */
  Page<JobEntity> findByTargetEntityTypeAndTargetEntityId(
      EntityType entityType, UUID entityId, Pageable pageable);

  /** Find jobs by target entity and status */
  Page<JobEntity> findByTargetEntityTypeAndTargetEntityIdAndStatus(
      EntityType entityType, UUID entityId, JobStatus status, Pageable pageable);

  /** Find jobs by status */
  Page<JobEntity> findByStatus(JobStatus status, Pageable pageable);

  /** Find jobs by job type */
  Page<JobEntity> findByJobType(JobType jobType, Pageable pageable);

  /** Find pending jobs */
  @Query("SELECT j FROM JobEntity j WHERE j.status = 'PENDING' ORDER BY j.createdAt ASC")
  List<JobEntity> findPendingJobs();

  /** Find running jobs */
  @Query("SELECT j FROM JobEntity j WHERE j.status = 'RUNNING' ORDER BY j.startedAt ASC")
  List<JobEntity> findRunningJobs();

  /** Find jobs by correlation ID */
  List<JobEntity> findByCorrelationId(String correlationId);

  /** The job of a request to the orchestrator. */
  Optional<JobEntity> findByRequestId(String requestId);

  /** Makes a repeated request wait until the first one is stored. Ends with the transaction. */
  @Query(
      value = "SELECT count(pg_advisory_xact_lock(hashtextextended('job-request:' || :id, 0)))",
      nativeQuery = true)
  long lockRequest(@Param("id") String requestId);

  /** Find stalled jobs (running for too long) */
  @Query("SELECT j FROM JobEntity j WHERE j.status = 'RUNNING' AND j.startedAt < :staleThreshold")
  List<JobEntity> findStalledJobs(@Param("staleThreshold") Instant staleThreshold);

  /** Find jobs by provider */
  Page<JobEntity> findByProviderId(UUID providerId, Pageable pageable);

  /** Count jobs by status */
  long countByStatus(JobStatus status);

  /** Count jobs by job type */
  long countByJobType(JobType jobType);
}
