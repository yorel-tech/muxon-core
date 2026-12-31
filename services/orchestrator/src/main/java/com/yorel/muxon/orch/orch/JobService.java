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
package com.yorel.muxon.orch.orch;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.orch.grpc.RequestId;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Core orchestrator service. Creates a Job, decomposes it into tasks, enqueues tasks for worker
 * pickup, and returns the Job synchronously so callers can immediately return a job reference to
 * the end user.
 *
 * <p>Only the {@code orch/} module writes to the {@code job} and {@code task_step} tables.
 */
@Service
public class JobService {

  private static final Logger log = LoggerFactory.getLogger(JobService.class);

  @Autowired private JobRepository jobRepository;

  @Autowired private CommandQueue commandQueue;

  /**
   * Create a job for the given workflow, enqueue its task(s) to the CommandQueue, and return a
   * gRPC-ready {@link JobResponse}. A repeated request gets the job of the first one.
   *
   * @param jobType the type of workflow (e.g. VM_CREATE)
   * @param entityType the entity this job operates on
   * @param entityId UUID of the target entity (e.g. VM id)
   * @param correlationId caller-supplied trace/correlation id
   * @param queueType the command queue type string (e.g. "VM_CREATE_COMMAND")
   * @param taskPayload enriched payload forwarded to the worker via CommandQueue
   */
  @Transactional
  public JobResponse createJob(
      JobType jobType,
      EntityType entityType,
      UUID entityId,
      String correlationId,
      String queueType,
      Map<String, Object> taskPayload) {

    String requestId = RequestId.current();
    if (requestId != null) {
      jobRepository.lockRequest(requestId);
      Optional<JobEntity> first = jobRepository.findByRequestId(requestId);
      if (first.isPresent()) {
        log.info("Request {} was repeated; its job is {}", requestId, first.get().getId());
        return toResponse(first.get());
      }
    }

    JobEntity job = new JobEntity();
    job.setJobType(jobType);
    job.setStatus(JobStatus.PENDING);
    job.setTargetEntityType(entityType);
    job.setTargetEntityId(entityId);
    job.setCorrelationId(correlationId);
    job.setRequestId(requestId);
    job.setProgressPercentage(0);
    job.setRetryCount(0);
    job.setMaxRetries(3);
    job.setCancellationRequested(false);
    job.setTotalSteps(1);
    job = jobRepository.save(job);
    log.info("Created job {} ({}) for entity {}/{}", job.getId(), jobType, entityType, entityId);

    // Enrich payload with jobId so the worker can publish task events referencing it
    Map<String, Object> enriched =
        new java.util.HashMap<>(taskPayload != null ? taskPayload : Map.of());
    enriched.put("jobId", job.getId().toString());

    if (log.isDebugEnabled()) {
      log.debug(
          "Job {} enqueue: queueType={}, correlationId={}, payloadSummary={}",
          job.getId(),
          queueType,
          correlationId,
          summarizePayloadForLog(enriched));
    }

    UUID taskId =
        commandQueue.sendCommand(
            CommandMessage.builder()
                .queueType(queueType)
                .entityType(com.yorel.muxon.api.model.EntityType.valueOf(entityType.name()))
                .entityId(entityId)
                .payload(enriched)
                .correlationId(correlationId)
                .source("orchestrator")
                .actorType("SYSTEM")
                .build());

    log.debug("Enqueued task {} for job {} (queueType={})", taskId, job.getId(), queueType);

    return toResponse(job);
  }

  /**
   * Cancel a job: mark it CANCELLED and mark any PENDING queue entries for its entity as failed.
   */
  @Transactional
  public JobResponse cancelJob(UUID jobId, String reason) {
    JobEntity job =
        jobRepository
            .findByIdForUpdate(jobId)
            .orElseThrow(() -> new IllegalArgumentException("Job not found: " + jobId));

    if (job.getStatus() == JobStatus.COMPLETED
        || job.getStatus() == JobStatus.FAILED
        || job.getStatus() == JobStatus.CANCELLED) {
      throw new IllegalStateException("Cannot cancel job in state: " + job.getStatus());
    }

    job.setStatus(JobStatus.CANCELLED);
    job.setCancellationRequested(true);
    job.setCancellationReason(reason);
    job.setCompletedAt(Instant.now());
    job = jobRepository.save(job);
    log.info("Cancelled job {} — {}", jobId, reason);
    return toResponse(job);
  }

  /** Read a job by id and map to gRPC response. */
  @Transactional(readOnly = true)
  public JobResponse getJob(UUID jobId) {
    JobEntity job =
        jobRepository
            .findById(jobId)
            .orElseThrow(() -> new IllegalArgumentException("Job not found: " + jobId));
    return toResponse(job);
  }

  /** Read a job by id if it targets a VM, content library or content item of the tenant. */
  @Transactional(readOnly = true)
  public JobResponse getTenantJob(UUID tenantId, UUID jobId) {
    return jobRepository
        .findByIdAndTenantId(jobId, tenantId)
        .map(JobService::toResponse)
        .orElseThrow(() -> new IllegalArgumentException("Job not found: " + jobId));
  }

  /** List jobs for an entity, paged. */
  @Transactional(readOnly = true)
  public org.springframework.data.domain.Page<JobEntity> listJobs(
      EntityType entityType,
      UUID entityId,
      JobStatus status,
      org.springframework.data.domain.Pageable pageable) {

    if (entityType != null && entityId != null && status != null) {
      return jobRepository.findByTargetEntityTypeAndTargetEntityIdAndStatus(
          entityType, entityId, status, pageable);
    } else if (entityType != null && entityId != null) {
      return jobRepository.findByTargetEntityTypeAndTargetEntityId(entityType, entityId, pageable);
    } else if (status != null) {
      return jobRepository.findByStatus(status, pageable);
    }
    return jobRepository.findAll(pageable);
  }

  /**
   * List jobs that target a tenant's VMs, content libraries or content items, paged.
   *
   * @param entityId only jobs on this resource, or null for all of the tenant's
   */
  @Transactional(readOnly = true)
  public org.springframework.data.domain.Page<JobEntity> listTenantJobs(
      UUID tenantId,
      UUID entityId,
      JobStatus status,
      org.springframework.data.domain.Pageable pageable) {
    if (entityId != null) {
      return status != null
          ? jobRepository.findByTenantIdAndTargetEntityIdAndStatus(
              tenantId, entityId, status, pageable)
          : jobRepository.findByTenantIdAndTargetEntityId(tenantId, entityId, pageable);
    }
    return status != null
        ? jobRepository.findByTenantIdAndStatus(tenantId, status, pageable)
        : jobRepository.findByTenantId(tenantId, pageable);
  }

  /**
   * Safe, compact description of task payload for DEBUG logs (no credentials; large JSON as length
   * only).
   */
  static String summarizePayloadForLog(Map<String, Object> payload) {
    if (payload == null || payload.isEmpty()) {
      return "{}";
    }
    Map<String, Object> copy = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, Object> e : payload.entrySet()) {
      String k = e.getKey();
      Object v = e.getValue();
      if ("specJson".equals(k) && v instanceof String s) {
        copy.put(k, "chars=" + s.length());
      } else if ("isoContentItemIds".equals(k) && v instanceof java.util.List<?> list) {
        copy.put(k, "count=" + list.size() + " " + list);
      } else {
        copy.put(k, v);
      }
    }
    return copy.toString();
  }

  public static JobResponse toResponse(JobEntity job) {
    return JobResponse.newBuilder()
        .setJobId(job.getId().toString())
        .setStatus(job.getStatus().name())
        .setEntityId(job.getTargetEntityId().toString())
        .setEntityType(job.getTargetEntityType().name())
        .setTaskCount(job.getTotalSteps() != null ? job.getTotalSteps() : 1)
        .setTasksDone(job.getProgressPercentage() != null ? job.getProgressPercentage() / 100 : 0)
        .setCreatedAt(job.getCreatedAt() != null ? job.getCreatedAt().toString() : "")
        .setErrorMessage(job.getErrorMessage() != null ? job.getErrorMessage() : "")
        .setJobType(job.getJobType().name())
        .setStartedAt(job.getStartedAt() != null ? job.getStartedAt().toString() : "")
        .setCompletedAt(job.getCompletedAt() != null ? job.getCompletedAt().toString() : "")
        .setProgressPercentage(
            job.getProgressPercentage() != null ? job.getProgressPercentage() : 0)
        .setCurrentStep(job.getCurrentStep() != null ? job.getCurrentStep() : "")
        .build();
  }
}
