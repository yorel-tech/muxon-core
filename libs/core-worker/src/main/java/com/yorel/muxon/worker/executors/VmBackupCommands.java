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
package com.yorel.muxon.worker.executors;

import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmComputeSize;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.backup.Backup;
import com.yorel.muxon.providers.backup.BackupProvider;
import com.yorel.muxon.providers.backup.BackupRequest;
import com.yorel.muxon.providers.backup.NewVmRestore;
import com.yorel.muxon.providers.backup.RestoreNotStartedException;
import com.yorel.muxon.providers.backup.RestoredVm;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.proxmox.ProxmoxNicRenderer;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.queue.VmQueueCommands;
import com.yorel.muxon.worker.wiring.NodeTransferSlots;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Backs up VMs, deletes backups and restores them. What it did, it says as events. */
@Component
class VmBackupCommands {

  private static final Logger log = LoggerFactory.getLogger(VmBackupCommands.class);

  record Event(String type, Map<String, Object> payload) {}

  /**
   * @param error why the command failed, or null
   */
  record Outcome(List<Event> events, String error) {}

  /** What the executor knows about networks. */
  interface Networks {
    List<ResolvedNicAttachment> resolve(JsonNode spec, UUID subnetId, ProviderContext context);

    void protect(ProviderContext context, RestoredVm vm, List<ResolvedNicAttachment> networkCards);

    String nodeOf(ProviderContext context);

    UUID nodeId(ProviderContext context, String node);
  }

  private final TenantAwareVmProviderRegistry providers;
  private final VmRepository vms;
  private final StorageOverrideRepository storageOverrides;
  private final NodeTransferSlots slots;
  private final ObjectMapper json;

  VmBackupCommands(
      TenantAwareVmProviderRegistry providers,
      VmRepository vms,
      StorageOverrideRepository storageOverrides,
      NodeTransferSlots slots,
      ObjectMapper json) {
    this.providers = providers;
    this.vms = vms;
    this.storageOverrides = storageOverrides;
    this.slots = slots;
    this.json = json;
  }

  Outcome run(CommandMessage command, VmEntity vm, Networks networks) {
    Map<String, Object> payload = command.payload();
    return switch (command.queueType()) {
      case VmQueueCommands.BACKUP -> backUp(payload, vm);
      case VmQueueCommands.BACKUP_DELETE -> delete(payload);
      default ->
          Boolean.parseBoolean(text(payload, "replace"))
              ? restoreOver(payload, vm)
              : restoreAsNew(payload, vm, networks);
    };
  }

  private Outcome backUp(Map<String, Object> payload, VmEntity vm) {
    String backupId = text(payload, "backupId");
    try {
      BackupProvider provider = provider(payload);
      return new Outcome(
          List.of(
              made(
                  backupId,
                  slots.transfer(
                      nodeKey(payload, vm),
                      () -> provider.backUp(request(payload, vm, backupId))))),
          null);
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.warn("Backup of VM {} failed: {}", vm.getId(), e.getMessage(), e);
      return new Outcome(List.of(notMade(backupId, e)), String.valueOf(e.getMessage()));
    }
  }

  private static BackupRequest request(Map<String, Object> payload, VmEntity vm, String backupId) {
    return new BackupRequest(
        Integer.parseInt(vm.getExternalId()),
        text(payload, "storage"),
        // The ID finds the backup again if this worker dies before it can say that it is done.
        vm.getName() + " (" + vm.getExternalId() + "), Muxon backup " + backupId,
        Boolean.parseBoolean(text(payload, "protected")));
  }

  private static Event made(String backupId, Backup backup) {
    Map<String, Object> payload = new HashMap<>();
    payload.put("backup_id", backupId);
    payload.put("volume", backup.volume());
    payload.put("size_bytes", backup.sizeBytes());
    payload.put("made_at", backup.madeAt().toString());
    return new Event(EntityEventTypes.VM_BACKUP_FINISHED, payload);
  }

  private static Event notMade(String backupId, RuntimeException e) {
    return new Event(
        EntityEventTypes.VM_BACKUP_FINISHED,
        Map.of("backup_id", backupId, "error", String.valueOf(e.getMessage())));
  }

  private Outcome delete(Map<String, Object> payload) {
    Map<String, Object> result = new HashMap<>();
    result.put("backup_id", text(payload, "backupId"));
    String error = null;
    try {
      provider(payload).delete(text(payload, "volume"));
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      error = String.valueOf(e.getMessage());
      result.put("error", error);
    }
    return new Outcome(List.of(new Event(EntityEventTypes.VM_BACKUP_DELETED, result)), error);
  }

  private Outcome restoreOver(Map<String, Object> payload, VmEntity vm) {
    List<Event> events = new ArrayList<>();
    int vmid = Integer.parseInt(vm.getExternalId());
    String safetyId = text(payload, "backupId");
    try {
      BackupProvider provider = provider(payload);
      slots.transfer(
          nodeKey(payload, vm),
          () -> {
            if (!safetyId.isEmpty()) {
              try {
                events.add(made(safetyId, provider.backUp(request(payload, vm, safetyId))));
              } catch (RuntimeException e) {
                Interruptions.rethrow(e);
                events.add(notMade(safetyId, e));
                throw new RestoreNotStartedException(
                    "The VM is unchanged, because the backup before the restore failed: "
                        + e.getMessage(),
                    false,
                    e);
              }
            }
            return provider.restoreOver(vmid, text(payload, "volume"));
          });
      events.add(
          new Event(
              EntityEventTypes.VM_RESTORED,
              Map.of("replaced", true, "spec", text(payload, "specJson"))));
      return new Outcome(events, null);
    } catch (RestoreNotStartedException e) {
      events.add(failed(false, e.snapshotsDeleted()));
      return new Outcome(events, e.getMessage());
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.error("Restore over VM {} failed: {}", vm.getId(), e.getMessage(), e);
      events.add(failed(true, true));
      return new Outcome(events, String.valueOf(e.getMessage()));
    }
  }

  private static Event failed(boolean changed, boolean snapshotsDeleted) {
    return new Event(
        EntityEventTypes.VM_RESTORE_FAILED,
        Map.of("changed", changed, "snapshots_deleted", snapshotsDeleted));
  }

  private Outcome restoreAsNew(Map<String, Object> payload, VmEntity vm, Networks networks) {
    try {
      JsonNode spec = json.readTree(vm.getSpec());
      UUID grantId = vm.getTenantDatacenterGrantId();
      ProviderContext context =
          providers
              .createContextForNewVm(
                  grantId, vm.getId(), VmComputeSize.fromSpec(vm.getSpec()).memoryMb())
              .orElseThrow(() -> new IllegalStateException("Failed to create provider context"));
      var vmProvider =
          providers
              .resolveProviderForTenantDatacenter(grantId)
              .orElseThrow(() -> new IllegalStateException("No provider available for datacenter"));
      List<ResolvedNicAttachment> nics = networks.resolve(spec, vm.getSubnetId(), context);
      String node = networks.nodeOf(context);
      UUID providerId = UUID.fromString(text(payload, "providerId"));
      RestoredVm restored =
          slots.transfer(
              providerId + "/" + node,
              () ->
                  provider(payload)
                      .restoreAsNew(
                          new NewVmRestore(
                              vm.getId(),
                              vm.getName(),
                              node,
                              text(payload, "volume"),
                              storageOf(spec, vmProvider.id()),
                              ProxmoxNicRenderer.renderAll(nics),
                              vms.findHeldNumbers(providerId))));
      Map<String, Object> done = new HashMap<>();
      done.put("external_id", String.valueOf(restored.vmid()));
      UUID nodeId = networks.nodeId(context, restored.node());
      if (nodeId != null) {
        done.put("node_id", nodeId.toString());
      }
      try {
        networks.protect(context, restored, nics);
      } catch (RuntimeException e) {
        Interruptions.rethrow(e);
        // Without its rules the VM must not run, but it exists and can be deleted.
        done.put("error_code", VmFirewallActivation.FAILURE_CODE);
        return new Outcome(
            List.of(
                new Event(EntityEventTypes.VM_RESTORED, done),
                new Event(EntityEventTypes.VM_CREATION_FAILED, failure(e))),
            String.valueOf(e.getMessage()));
      }
      String error = null;
      if (Boolean.parseBoolean(text(payload, "start"))) {
        VmOperationResult started =
            vmProvider
                .startVm(
                    VmOperationRequest.builder()
                        .vmId(vm.getId())
                        .externalVmId(String.valueOf(restored.vmid()))
                        .build())
                .join();
        boolean runs = started.resultType() == VmOperationResult.ResultType.SUCCESS;
        done.put("running", runs);
        error = runs ? null : "The VM is restored but did not start: " + started.message();
      }
      return new Outcome(List.of(new Event(EntityEventTypes.VM_RESTORED, done)), error);
    } catch (RuntimeException e) {
      Interruptions.rethrow(e);
      log.error("Restore as VM {} failed: {}", vm.getId(), e.getMessage(), e);
      return new Outcome(
          List.of(new Event(EntityEventTypes.VM_CREATION_FAILED, failure(e))),
          String.valueOf(e.getMessage()));
    }
  }

  private static Map<String, Object> failure(RuntimeException e) {
    return Map.of("error_code", "RESTORE_FAILED", "message", String.valueOf(e.getMessage()));
  }

  /** Proxmox puts all disks of a restored VM on one storage. */
  private String storageOf(JsonNode spec, String providerId) {
    return DiskStorageNames.resolve(spec, providerId, storageOverrides).stream()
        .filter(name -> !name.isBlank())
        .findFirst()
        .orElse(null);
  }

  private BackupProvider provider(Map<String, Object> payload) {
    return providers
        .backupsOf(UUID.fromString(text(payload, "providerId")))
        .orElseThrow(() -> new IllegalStateException("This provider does not support backups"));
  }

  private static String nodeKey(Map<String, Object> payload, VmEntity vm) {
    return text(payload, "providerId") + "/" + (vm.getNodeId() == null ? "" : vm.getNodeId());
  }

  private static String text(Map<String, Object> payload, String key) {
    Object value = payload.get(key);
    return value == null ? "" : value.toString();
  }
}
