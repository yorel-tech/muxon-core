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
package com.yorel.muxon.services.task;

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.db.claims.SingleCopy;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.TaskLogRepository;
import com.yorel.muxon.db.repository.TaskStepRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.services.statemachine.EntityStateMachine;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskMonitoringService {

  /** Longer than any repeated call to the orchestrator takes. */
  private static final Duration CREATION_REQUEST = Duration.ofMinutes(5);

  private static final Logger logger = LoggerFactory.getLogger(TaskMonitoringService.class);

  @Autowired private JobRepository jobRepository;

  @Autowired private TaskStepRepository taskStepRepository;

  @Autowired private TaskLogRepository taskLogRepository;

  @Autowired private VmRepository vmRepository;

  @Autowired private EntityStateMachine entityStateMachine;

  @Value("${muxon.tasks.stale-threshold:300}")
  private int staleThresholdSeconds;

  @Value("${muxon.tasks.cleanup-after-days:30}")
  private int cleanupAfterDays;

  /**
   * Fails VMs whose creation nobody works on: Core died before the orchestrator got the request.
   * Otherwise they would stay in PENDING and hold the tenant's quota.
   */
  @SingleCopy
  @Scheduled(fixedDelay = 60000)
  @Transactional
  public void failLostCreations() {
    for (UUID vmId : vmRepository.findWithLostCreation(Instant.now().minus(CREATION_REQUEST))) {
      if (vmRepository.markCreateDispatchFailed(vmId) > 0) {
        logger.warn("VM {} failed: the request to create it got lost", vmId);
      }
    }
  }

  @SingleCopy
  @Scheduled(fixedDelay = 60000)
  @Transactional
  public void checkTimeouts() {
    try {
      List<JobEntity> runningJobs = jobRepository.findRunningJobs();
      Instant now = Instant.now();
      int timeoutCount = 0;

      for (JobEntity job : runningJobs) {
        if (job.getTimeoutAt() != null && now.isAfter(job.getTimeoutAt())) {
          logger.warn("Task {} has timed out (timeout: {})", job.getId(), job.getTimeoutAt());

          job.setStatus(JobStatus.FAILED);
          job.setCompletedAt(now);
          job.setErrorMessage(
              "Task timed out after "
                  + ChronoUnit.SECONDS.between(job.getStartedAt(), now)
                  + " seconds");

          jobRepository.save(job);
          entityStateMachine.updateStateForTaskStatus(
              job.getTargetEntityId(), job, JobStatus.FAILED);

          timeoutCount++;
        }
      }

      if (timeoutCount > 0) {
        logger.info("Timed out {} tasks", timeoutCount);
      }
    } catch (Exception e) {
      logger.error("Error checking task timeouts", e);
    }
  }

  @SingleCopy
  @Scheduled(fixedDelay = 60000)
  @Transactional
  public void checkStaleHeartbeats() {
    try {
      List<JobEntity> runningJobs = jobRepository.findRunningJobs();
      Instant staleThreshold = Instant.now().minusSeconds(staleThresholdSeconds);
      int staleCount = 0;

      for (JobEntity job : runningJobs) {
        if (job.getLastHeartbeatAt() != null && job.getLastHeartbeatAt().isBefore(staleThreshold)) {
          logger.warn(
              "Task {} has stale heartbeat (last: {})", job.getId(), job.getLastHeartbeatAt());

          job.setStatus(JobStatus.FAILED);
          job.setCompletedAt(Instant.now());
          job.setErrorMessage(
              "Task stalled - no heartbeat for " + staleThresholdSeconds + " seconds");

          jobRepository.save(job);
          entityStateMachine.updateStateForTaskStatus(
              job.getTargetEntityId(), job, JobStatus.FAILED);

          staleCount++;
        }
      }

      if (staleCount > 0) {
        logger.info("Failed {} stale tasks", staleCount);
      }
    } catch (Exception e) {
      logger.error("Error checking stale heartbeats", e);
    }
  }

  @SingleCopy
  @Scheduled(fixedDelay = 3600000)
  @Transactional
  public void checkCancellationRequests() {
    try {
      List<JobEntity> runningJobs = jobRepository.findRunningJobs();
      int cancelledCount = 0;

      for (JobEntity job : runningJobs) {
        if (Boolean.TRUE.equals(job.getCancellationRequested())) {
          logger.info("Processing cancellation request for task {}", job.getId());

          job.setStatus(JobStatus.CANCELLED);
          job.setCompletedAt(Instant.now());
          if (job.getErrorMessage() == null) {
            job.setErrorMessage(
                "Task cancelled: "
                    + (job.getCancellationReason() != null
                        ? job.getCancellationReason()
                        : "User requested"));
          }

          jobRepository.save(job);
          entityStateMachine.updateStateForTaskStatus(
              job.getTargetEntityId(), job, JobStatus.CANCELLED);

          cancelledCount++;
        }
      }

      if (cancelledCount > 0) {
        logger.info("Cancelled {} tasks", cancelledCount);
      }
    } catch (Exception e) {
      logger.error("Error processing cancellation requests", e);
    }
  }

  @SingleCopy
  @Scheduled(cron = "0 0 2 * * ?")
  @Transactional
  public void cleanupOldTasks() {
    try {
      Instant cutoffDate = Instant.now().minus(cleanupAfterDays, ChronoUnit.DAYS);

      List<JobEntity> oldJobs =
          jobRepository.findAll().stream()
              .filter(
                  job -> job.getCompletedAt() != null && job.getCompletedAt().isBefore(cutoffDate))
              .filter(
                  job ->
                      job.getStatus() == JobStatus.COMPLETED
                          || job.getStatus() == JobStatus.FAILED
                          || job.getStatus() == JobStatus.CANCELLED)
              .toList();

      int deletedCount = 0;
      for (JobEntity job : oldJobs) {
        taskLogRepository.deleteByTaskId(job.getId());
        taskStepRepository.deleteByTaskId(job.getId());
        jobRepository.delete(job);
        deletedCount++;
      }

      if (deletedCount > 0) {
        logger.info("Cleaned up {} old tasks (older than {} days)", deletedCount, cleanupAfterDays);
      }
    } catch (Exception e) {
      logger.error("Error cleaning up old tasks", e);
    }
  }

  public TaskMonitoringStats getMonitoringStats() {
    TaskMonitoringStats stats = new TaskMonitoringStats();
    stats.setPendingTasks(jobRepository.countByStatus(JobStatus.PENDING));
    stats.setRunningTasks(jobRepository.countByStatus(JobStatus.RUNNING));
    stats.setCompletedTasks(jobRepository.countByStatus(JobStatus.COMPLETED));
    stats.setFailedTasks(jobRepository.countByStatus(JobStatus.FAILED));
    stats.setCancelledTasks(jobRepository.countByStatus(JobStatus.CANCELLED));

    List<JobEntity> runningJobs = jobRepository.findRunningJobs();
    Instant staleThreshold = Instant.now().minusSeconds(staleThresholdSeconds);
    long staleCount =
        runningJobs.stream()
            .filter(
                job ->
                    job.getLastHeartbeatAt() != null
                        && job.getLastHeartbeatAt().isBefore(staleThreshold))
            .count();
    stats.setStaleTasks(staleCount);

    return stats;
  }

  public static class TaskMonitoringStats {
    private long pendingTasks;
    private long runningTasks;
    private long completedTasks;
    private long failedTasks;
    private long cancelledTasks;
    private long staleTasks;

    public long getPendingTasks() {
      return pendingTasks;
    }

    public void setPendingTasks(long pendingTasks) {
      this.pendingTasks = pendingTasks;
    }

    public long getRunningTasks() {
      return runningTasks;
    }

    public void setRunningTasks(long runningTasks) {
      this.runningTasks = runningTasks;
    }

    public long getCompletedTasks() {
      return completedTasks;
    }

    public void setCompletedTasks(long completedTasks) {
      this.completedTasks = completedTasks;
    }

    public long getFailedTasks() {
      return failedTasks;
    }

    public void setFailedTasks(long failedTasks) {
      this.failedTasks = failedTasks;
    }

    public long getCancelledTasks() {
      return cancelledTasks;
    }

    public void setCancelledTasks(long cancelledTasks) {
      this.cancelledTasks = cancelledTasks;
    }

    public long getStaleTasks() {
      return staleTasks;
    }

    public void setStaleTasks(long staleTasks) {
      this.staleTasks = staleTasks;
    }
  }
}
