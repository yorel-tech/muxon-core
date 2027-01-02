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
package com.yorel.muxon.controllers;

import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.grpc.workflow.v1.CancelJobRequest;
import com.yorel.muxon.grpc.workflow.v1.CancelJobResponse;
import com.yorel.muxon.grpc.workflow.v1.GetJobRequest;
import com.yorel.muxon.grpc.workflow.v1.JobQueryServiceGrpc;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.ListJobsRequest;
import com.yorel.muxon.grpc.workflow.v1.ListJobsResponse;
import com.yorel.muxon.services.OperationErrorText;
import com.yorel.muxon.services.task.JobTargetNameService;
import io.grpc.StatusRuntimeException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller for the /api/v1/jobs endpoints and the job list of a tenant.
 *
 * <p>Read-only + cancel. Jobs are never created directly; they are always created as side effects
 * of workflow API calls (e.g. POST /api/v1/vms).
 *
 * <p>All requests are forwarded to the orchestrator's {@link JobQueryServiceGrpc} via gRPC.
 */
@RestController
@RequestMapping("/api/v1")
public class JobsController {

  private static final Logger log = LoggerFactory.getLogger(JobsController.class);

  @Autowired private JobQueryServiceGrpc.JobQueryServiceBlockingStub jobQueryStub;

  @Autowired private JobTargetNameService jobTargetNameService;

  @Autowired private OperationErrorText operationErrorText;

  @Autowired private VmMoves moves;

  /**
   * List jobs, optionally filtered by entity.
   *
   * @param entityId required in practice — scope results to a specific entity
   * @param entityType VM | NODE | CONTENT_LIBRARY etc. (optional)
   * @param status PENDING | RUNNING | COMPLETED | FAILED | CANCELLED (optional)
   * @param page 0-based page index (default 0)
   * @param size page size (default 20)
   */
  @GetMapping("/jobs")
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<?> listJobs(
      @RequestParam(required = false) UUID entityId,
      @RequestParam(required = false) String entityType,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    try {
      ListJobsRequest.Builder req = ListJobsRequest.newBuilder().setPage(page).setSize(size);
      if (entityId != null) req.setEntityId(entityId.toString());
      if (entityType != null) req.setEntityType(entityType);
      if (status != null) req.setStatus(status);

      ListJobsResponse response = jobQueryStub.listJobs(req.build());
      return ResponseEntity.ok(toRestResponse(response));
    } catch (StatusRuntimeException e) {
      return handleGrpcError(e);
    }
  }

  /**
   * List jobs on a tenant's VMs and content libraries, newest first.
   *
   * @param entityId only jobs on this VM, content library or content item (optional)
   * @param status PENDING | RUNNING | COMPLETED | FAILED | CANCELLED (optional)
   * @param page 0-based page index (default 0)
   * @param size page size (default 20)
   */
  @GetMapping("/tenants/{tenantId}/jobs")
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<?> listTenantJobs(
      @PathVariable UUID tenantId,
      @RequestParam(required = false) UUID entityId,
      @RequestParam(required = false) String status,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    try {
      ListJobsRequest.Builder req =
          ListJobsRequest.newBuilder().setTenantId(tenantId.toString()).setPage(page).setSize(size);
      if (entityId != null) req.setEntityId(entityId.toString());
      if (status != null) req.setStatus(status);

      return ResponseEntity.ok(toRestResponse(jobQueryStub.listJobs(req.build())));
    } catch (StatusRuntimeException e) {
      return handleGrpcError(e);
    }
  }

  /** Get a job on one of the tenant's VMs or content libraries. */
  @GetMapping("/tenants/{tenantId}/jobs/{jobId}")
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<?> getTenantJob(@PathVariable UUID tenantId, @PathVariable UUID jobId) {
    try {
      JobResponse response =
          jobQueryStub.getJob(
              GetJobRequest.newBuilder()
                  .setJobId(jobId.toString())
                  .setTenantId(tenantId.toString())
                  .build());
      return ResponseEntity.ok(
          toJobDto(response, jobTargetNameService.findNames(List.of(response))));
    } catch (StatusRuntimeException e) {
      return handleGrpcError(e);
    }
  }

  /** Get a single job by ID. */
  @GetMapping("/jobs/{jobId}")
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<?> getJob(@PathVariable UUID jobId) {
    try {
      JobResponse response =
          jobQueryStub.getJob(GetJobRequest.newBuilder().setJobId(jobId.toString()).build());
      return ResponseEntity.ok(
          toJobDto(response, jobTargetNameService.findNames(List.of(response))));
    } catch (StatusRuntimeException e) {
      return handleGrpcError(e);
    }
  }

  /** Cancel a job. */
  @PostMapping("/jobs/{jobId}/cancel")
  @RequiresPermission(Permission.Actions.VM_MANAGE)
  public ResponseEntity<?> cancelJob(
      @PathVariable UUID jobId, @RequestBody(required = false) Map<String, String> body) {
    try {
      if (moves.runningOfJob(jobId).isPresent()) {
        // Ending the job alone would leave the hypervisor at work.
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(
                Map.of(
                    "accepted",
                    false,
                    "error",
                    "This job moves the VM to another server. A system administrator can cancel the"
                        + " move. Stopping the VM cancels it as well."));
      }
      String reason =
          body != null
              ? body.getOrDefault("reason", "User requested cancellation")
              : "User requested cancellation";
      CancelJobResponse response =
          jobQueryStub.cancelJob(
              CancelJobRequest.newBuilder().setJobId(jobId.toString()).setReason(reason).build());
      if (response.getAccepted()) {
        return ResponseEntity.ok(Map.of("accepted", true, "jobId", jobId.toString()));
      } else {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(Map.of("accepted", false, "error", response.getErrorMessage()));
      }
    } catch (StatusRuntimeException e) {
      return handleGrpcError(e);
    }
  }

  // ── mapping helpers ────────────────────────────────────────────────────────

  private Map<String, Object> toJobDto(JobResponse r, Map<String, String> targetNames) {
    Map<String, Object> dto = new LinkedHashMap<>();
    dto.put("id", r.getJobId());
    dto.put("jobType", r.getJobType());
    dto.put("status", r.getStatus());
    dto.put("entityId", r.getEntityId());
    dto.put("entityType", r.getEntityType());
    dto.put("entityName", targetNames.get(r.getEntityId()));
    dto.put("taskCount", r.getTaskCount());
    dto.put("tasksDone", r.getTasksDone());
    dto.put("progressPercentage", r.getProgressPercentage());
    dto.put("currentStep", emptyToNull(r.getCurrentStep()));
    dto.put("createdAt", r.getCreatedAt());
    dto.put("startedAt", emptyToNull(r.getStartedAt()));
    dto.put("completedAt", emptyToNull(r.getCompletedAt()));
    dto.put("errorMessage", operationErrorText.forCaller(r.getErrorMessage()));
    return dto;
  }

  private static String emptyToNull(String value) {
    return value.isEmpty() ? null : value;
  }

  private Map<String, Object> toRestResponse(ListJobsResponse response) {
    Map<String, String> targetNames = jobTargetNameService.findNames(response.getJobsList());
    List<Map<String, Object>> items =
        response.getJobsList().stream().map(job -> toJobDto(job, targetNames)).toList();
    return Map.of("jobs", items, "total", response.getTotal());
  }

  private ResponseEntity<?> handleGrpcError(StatusRuntimeException e) {
    return switch (e.getStatus().getCode()) {
      case NOT_FOUND -> ResponseEntity.notFound().build();
      case INVALID_ARGUMENT ->
          ResponseEntity.badRequest().body(Map.of("error", e.getStatus().getDescription()));
      default -> {
        log.error("gRPC error from orchestrator: {}", e.getMessage());
        yield ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .body(Map.of("error", "Orchestrator unavailable: " + e.getStatus().getDescription()));
      }
    };
  }
}
