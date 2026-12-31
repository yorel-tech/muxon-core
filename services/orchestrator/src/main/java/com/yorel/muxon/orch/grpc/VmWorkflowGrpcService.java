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
package com.yorel.muxon.orch.grpc;

import com.yorel.muxon.api.enums.EntityType;
import com.yorel.muxon.api.enums.JobType;
import com.yorel.muxon.grpc.workflow.v1.AttachIsoVMRequest;
import com.yorel.muxon.grpc.workflow.v1.BackUpVMRequest;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.CreateVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DeleteVMBackupRequest;
import com.yorel.muxon.grpc.workflow.v1.DeleteVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DetachIsoVMRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.MigrateVMRequest;
import com.yorel.muxon.grpc.workflow.v1.PowerOffVMRequest;
import com.yorel.muxon.grpc.workflow.v1.PowerOnVMRequest;
import com.yorel.muxon.grpc.workflow.v1.PublishVMTemplateRequest;
import com.yorel.muxon.grpc.workflow.v1.ResizeVMRequest;
import com.yorel.muxon.grpc.workflow.v1.ResolveConsoleRequest;
import com.yorel.muxon.grpc.workflow.v1.RestartVMRequest;
import com.yorel.muxon.grpc.workflow.v1.RestoreVMRequest;
import com.yorel.muxon.grpc.workflow.v1.ResumeVMRequest;
import com.yorel.muxon.grpc.workflow.v1.SuspendVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMSnapshotRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.orch.orch.JobService;
import com.yorel.muxon.spi.queue.VmConsoleResolvePayloadKeys;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import io.grpc.stub.StreamObserver;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * gRPC implementation of {@link VMWorkflowServiceGrpc.VMWorkflowServiceImplBase}. Each method
 * creates a Job + enqueues a task via {@link JobService} and returns a {@link JobResponse}.
 */
@Service
public class VmWorkflowGrpcService extends VMWorkflowServiceGrpc.VMWorkflowServiceImplBase {

  private static final Logger log = LoggerFactory.getLogger(VmWorkflowGrpcService.class);

  private final JobService jobService;

  public VmWorkflowGrpcService(JobService jobService) {
    this.jobService = jobService;
  }

  @Override
  public void createVM(CreateVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          Map<String, Object> payload = new HashMap<>();
          payload.put("specJson", request.getSpecJson());
          payload.put("tenantDatacenterGrantId", request.getTenantDatacenterGrantId());
          if (!request.getSourceImagePath().isBlank()) {
            payload.put("sourceImagePath", request.getSourceImagePath());
          }
          if (!request.getIsoContentIdsList().isEmpty()) {
            payload.put("isoContentItemIds", request.getIsoContentIdsList());
          }
          log.debug(
              "VM workflow gRPC createVM: vmId={}, correlationId={}, grantId={}, specJsonChars={}, "
                  + "sourceImagePathSet={}, isoContentIdCount={}",
              request.getVmId(),
              request.getCorrelationId(),
              request.getTenantDatacenterGrantId(),
              request.getSpecJson() != null ? request.getSpecJson().length() : 0,
              !request.getSourceImagePath().isBlank(),
              request.getIsoContentIdsList().size());
          return jobService.createJob(
              JobType.VM_CREATE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_CREATE_COMMAND",
              payload);
        });
  }

  @Override
  public void deleteVM(DeleteVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC deleteVM: vmId={}, correlationId={}, externalIdSet={}, grantIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getExternalId().isBlank(),
              !request.getGrantId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_DELETE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_DELETE_COMMAND",
              payload);
        });
  }

  @Override
  public void powerOnVM(PowerOnVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC powerOnVM: vmId={}, correlationId={}, grantIdSet={}, externalIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_START,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_START_COMMAND",
              payload);
        });
  }

  @Override
  public void powerOffVM(PowerOffVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC powerOffVM: vmId={}, correlationId={}, grantIdSet={}, externalIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_STOP,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_STOP_COMMAND",
              payload);
        });
  }

  @Override
  public void restartVM(RestartVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC restartVM: vmId={}, correlationId={}, grantIdSet={}, externalIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_RESTART,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_RESTART_COMMAND",
              payload);
        });
  }

  @Override
  public void suspendVM(SuspendVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC suspendVM: vmId={}, correlationId={}, grantIdSet={}, externalIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_SUSPEND,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_SUSPEND_COMMAND",
              payload);
        });
  }

  @Override
  public void resumeVM(ResumeVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC resumeVM: vmId={}, correlationId={}, grantIdSet={}, externalIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          return jobService.createJob(
              JobType.VM_RESUME,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_RESUME_COMMAND",
              payload);
        });
  }

  @Override
  public void migrateVM(MigrateVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC migrateVM: vmId={}, correlationId={}, targetNodeIdSet={}, grantIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getTargetNodeId().isBlank(),
              !request.getGrantId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          if (!request.getTargetNodeId().isBlank()) {
            payload.put("targetNodeId", request.getTargetNodeId());
          }
          return jobService.createJob(
              JobType.VM_MIGRATE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_MIGRATE_COMMAND",
              payload);
        });
  }

  @Override
  public void attachIso(AttachIsoVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC attachIso: vmId={}, correlationId={}, isoContentItemId={}, grantIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              request.getIsoContentId(),
              !request.getGrantId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          payload.put("isoContentItemId", request.getIsoContentId());
          return jobService.createJob(
              JobType.VM_ATTACH_ISO,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_ATTACH_ISO_COMMAND",
              payload);
        });
  }

  @Override
  public void changeDevice(
      ChangeVMDeviceRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC changeDevice: vmId={}, kind={}, action={}, slot={}",
              request.getVmId(),
              request.getDeviceKind(),
              request.getAction(),
              request.getSlot());
          Map<String, Object> payload = simpleVmPayload("", request.getGrantId());
          payload.put("deviceKind", request.getDeviceKind());
          payload.put("action", request.getAction());
          payload.put("slot", request.getSlot());
          return jobService.createJob(
              JobType.valueOf(
                  "VM_"
                      + request.getAction().toUpperCase(java.util.Locale.ROOT)
                      + "_"
                      + request.getDeviceKind().toUpperCase(java.util.Locale.ROOT)),
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_DEVICE_CHANGE_COMMAND",
              payload);
        });
  }

  @Override
  public void detachIso(DetachIsoVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC detachIso: vmId={}, correlationId={}, deviceName={}, grantIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              request.getDeviceName(),
              !request.getGrantId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          payload.put("deviceName", request.getDeviceName());
          return jobService.createJob(
              JobType.VM_DETACH_ISO,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_DETACH_ISO_COMMAND",
              payload);
        });
  }

  @Override
  public void publishVMTemplate(
      PublishVMTemplateRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC publishVMTemplate: vmId={}, correlationId={}, contentItemId={}, grantIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              request.getContentItemId(),
              !request.getGrantId().isBlank());
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          payload.put("contentItemId", request.getContentItemId());
          return jobService.createJob(
              JobType.VM_PUBLISH_TEMPLATE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              "VM_PUBLISH_TEMPLATE_COMMAND",
              payload);
        });
  }

  @Override
  public void resolveConsole(
      ResolveConsoleRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          log.debug(
              "VM workflow gRPC resolveConsole: vmId={}, correlationId={}, grantIdSet={}, "
                  + "externalIdSet={}, nodeIdSet={}, providerIdSet={}",
              request.getVmId(),
              request.getCorrelationId(),
              !request.getGrantId().isBlank(),
              !request.getExternalId().isBlank(),
              !request.getNodeId().isBlank(),
              !request.getProviderId().isBlank());
          Map<String, Object> payload = new HashMap<>();
          payload.put("tenantDatacenterGrantId", request.getGrantId());
          payload.put("externalId", request.getExternalId());
          payload.put("nodeId", request.getNodeId());
          if (!request.getProviderId().isBlank()) {
            payload.put(VmConsoleResolvePayloadKeys.PROVIDER_ID, request.getProviderId());
          }
          return jobService.createJob(
              JobType.VM_CONSOLE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              VmQueueCommands.CONSOLE_RESOLVE,
              payload);
        });
  }

  @Override
  public void resizeVM(ResizeVMRequest request, StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          if (request.getCpus() > 0) {
            payload.put("cpus", request.getCpus());
          }
          if (request.getMemoryMb() > 0) {
            payload.put("memoryMb", request.getMemoryMb());
          }
          Map<String, Long> disks = new HashMap<>();
          request.getDiskSizesMbMap().forEach((slot, size) -> disks.put(slot.toString(), size));
          payload.put("diskSizesMb", disks);
          return jobService.createJob(
              JobType.VM_RESIZE,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              VmQueueCommands.RESIZE,
              payload);
        });
  }

  @Override
  public void createVMSnapshot(
      VMSnapshotRequest request, StreamObserver<JobResponse> responseObserver) {
    snapshotJob(JobType.VM_SNAPSHOT, VmQueueCommands.SNAPSHOT_CREATE, request, responseObserver);
  }

  @Override
  public void deleteVMSnapshot(
      VMSnapshotRequest request, StreamObserver<JobResponse> responseObserver) {
    snapshotJob(
        JobType.VM_SNAPSHOT_DELETE, VmQueueCommands.SNAPSHOT_DELETE, request, responseObserver);
  }

  @Override
  public void revertVMSnapshot(
      VMSnapshotRequest request, StreamObserver<JobResponse> responseObserver) {
    snapshotJob(
        JobType.VM_SNAPSHOT_REVERT, VmQueueCommands.SNAPSHOT_REVERT, request, responseObserver);
  }

  @Override
  public void backUpVM(BackUpVMRequest request, StreamObserver<JobResponse> responseObserver) {
    backupJob(
        JobType.VM_BACKUP,
        VmQueueCommands.BACKUP,
        request.getVmId(),
        request.getCorrelationId(),
        Map.of(
            "providerId", request.getProviderId(),
            "backupId", request.getBackupId(),
            "storage", request.getStorage(),
            "protected", request.getProtected()),
        responseObserver);
  }

  @Override
  public void deleteVMBackup(
      DeleteVMBackupRequest request, StreamObserver<JobResponse> responseObserver) {
    backupJob(
        JobType.VM_BACKUP_DELETE,
        VmQueueCommands.BACKUP_DELETE,
        request.getVmId(),
        request.getCorrelationId(),
        Map.of(
            "providerId", request.getProviderId(),
            "backupId", request.getBackupId(),
            "volume", request.getVolume()),
        responseObserver);
  }

  @Override
  public void restoreVM(RestoreVMRequest request, StreamObserver<JobResponse> responseObserver) {
    backupJob(
        JobType.VM_RESTORE,
        VmQueueCommands.RESTORE,
        request.getVmId(),
        request.getCorrelationId(),
        Map.of(
            "providerId", request.getProviderId(),
            "volume", request.getVolume(),
            "start", request.getStart(),
            "replace", request.getReplace(),
            "specJson", request.getSpecJson(),
            "backupId", request.getBackupId(),
            "storage", request.getStorage(),
            "protected", request.getProtected()),
        responseObserver);
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  private void backupJob(
      JobType jobType,
      String queueType,
      String vmId,
      String correlationId,
      Map<String, Object> payload,
      StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () ->
            jobService.createJob(
                jobType,
                EntityType.VM,
                UUID.fromString(vmId),
                correlationId,
                queueType,
                new HashMap<>(payload)));
  }

  private void snapshotJob(
      JobType jobType,
      String queueType,
      VMSnapshotRequest request,
      StreamObserver<JobResponse> responseObserver) {
    handleRequest(
        responseObserver,
        () -> {
          Map<String, Object> payload =
              simpleVmPayload(request.getExternalId(), request.getGrantId());
          payload.put("snapshotId", request.getSnapshotId());
          return jobService.createJob(
              jobType,
              EntityType.VM,
              UUID.fromString(request.getVmId()),
              request.getCorrelationId(),
              queueType,
              payload);
        });
  }

  private Map<String, Object> simpleVmPayload(String externalId, String grantId) {
    Map<String, Object> p = new HashMap<>();
    if (!externalId.isBlank()) p.put("externalId", externalId);
    if (!grantId.isBlank()) p.put("tenantDatacenterGrantId", grantId);
    return p;
  }

  @FunctionalInterface
  private interface JobSupplier {
    JobResponse get() throws Exception;
  }

  private void handleRequest(StreamObserver<JobResponse> obs, JobSupplier supplier) {
    try {
      obs.onNext(supplier.get());
      obs.onCompleted();
    } catch (Exception e) {
      obs.onError(FailedCall.toStatus(e));
    }
  }
}
