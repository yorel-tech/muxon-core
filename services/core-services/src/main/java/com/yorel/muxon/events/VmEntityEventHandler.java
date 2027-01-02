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
package com.yorel.muxon.events;

import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.customization.model.InstallSpec;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.model.VmSnapshotEntity;
import com.yorel.muxon.db.model.VmSnapshotStatus;
import com.yorel.muxon.db.moves.VmMove;
import com.yorel.muxon.db.moves.VmMoves;
import com.yorel.muxon.db.placement.PlacedVm;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.repository.VmSnapshotRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.services.VmDevices;
import com.yorel.muxon.services.VmSpecs;
import com.yorel.muxon.services.backup.VmBackupEvent;
import com.yorel.muxon.services.placement.VmPlacement;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Handles entity events for VM entities. Updates the {@code vm} table based on events published by
 * the worker via {@code EntityEventQueue}.
 *
 * <p>This replaces the direct VM state updates that were previously performed by the orchestrator's
 * the legacy orchestrator VM poller (which directly called {@code vmRepository.save()}).
 */
@Component
public class VmEntityEventHandler {

  private static final Logger log = LoggerFactory.getLogger(VmEntityEventHandler.class);

  @Autowired private VmRepository vmRepository;

  @Autowired private ContentItemRepository contentItemRepository;

  @Autowired private VmSnapshotRepository snapshotRepository;

  @Autowired private ObjectMapper objectMapper;

  @Autowired private ApplicationEventPublisher eventPublisher;

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  @Autowired private VmMoves moves;

  @Autowired private PlacementStore placementStore;

  @Autowired(required = false)
  private SubnetRepository subnetRepository;

  @Autowired(required = false)
  private EdgeReconcileTriggers edgeReconcileTriggers;

  @Transactional
  public void onCreated(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.ACTIVE);
          vm.setPowerState(VmPowerState.ON);
          vm.setStartedAt(Instant.now());
          String extId = (String) event.payload().get("external_id");
          if (extId != null) vm.setExternalId(extId);
          Object nodeId = event.payload().get("node_id");
          if (nodeId != null) vm.setNodeId(UUID.fromString(nodeId.toString()));
          Object ips = event.payload().get("ip_addresses");
          if (ips instanceof List<?> list) {
            vm.setIpAddresses(list.stream().map(Object::toString).toList());
          }
          log.info("VM {} created: external_id={}", event.entityId(), extId);
        });
  }

  @Transactional
  public void onCreationFailed(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.ERROR);
          log.warn("VM {} creation failed: {}", event.entityId(), event.payload().get("message"));
        });
  }

  @Transactional
  public void onPowerOn(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.ACTIVE);
          vm.setPowerState(VmPowerState.ON);
          vm.setStartedAt(Instant.now());
          log.info("VM {} powered on", event.entityId());
        });
  }

  @Transactional
  public void onPowerOff(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.STOPPED);
          vm.setPowerState(VmPowerState.OFF);
          vm.setStoppedAt(Instant.now());
          log.info("VM {} powered off", event.entityId());
        });
  }

  @Transactional
  public void onSuspended(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.SUSPENDED);
          vm.setPowerState(VmPowerState.SUSPENDED);
          log.info("VM {} suspended", event.entityId());
        });
  }

  @Transactional
  public void onDeleted(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.DELETED);
          vm.setPowerState(VmPowerState.UNKNOWN);
          vm.setReservedSpec(null);
          // The hypervisor deletes a VM's snapshots with it.
          snapshotRepository.deleteAllByVmId(vm.getId());
          log.info("VM {} deleted", event.entityId());
        });
  }

  @Transactional
  public void onDeletionFailed(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          // A second delete finds nothing on the hypervisor. The VM stays deleted.
          if (vm.getStatus() == VmStatus.DELETED) {
            log.info("VM {} is already deleted; ignoring a failed deletion", event.entityId());
            return;
          }
          vm.setStatus(VmStatus.ERROR);
          log.warn("VM {} deletion failed: {}", event.entityId(), event.payload().get("message"));
        });
  }

  @Transactional
  public void onOperationFailed(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          vm.setStatus(VmStatus.ERROR);
          log.warn(
              "VM {} operation failed (op={}, msg={})",
              event.entityId(),
              event.payload().get("operation"),
              event.payload().get("message"));
        });
  }

  /** The VM is where the hypervisor says, also when the move failed. Its status stays. */
  @Transactional
  public void onMoveEnded(EntityEventMessage event) {
    Map<String, Object> payload = event.payload();
    UUID moveId = UUID.fromString(payload.get("move_id").toString());
    VmMove.State state = VmMove.State.valueOf(payload.get("state").toString());
    UUID nodeId =
        payload.get("node_id") == null ? null : UUID.fromString(payload.get("node_id").toString());
    if (state == VmMove.State.DONE) {
      moves
          .find(moveId)
          .ifPresent(
              move ->
                  placementStore.saveDevices(
                      new PlacedVm(event.entityId(), nodeId, 0, 0, null, move.devices())));
    }
    moves.end(moveId, state, text(payload.get("error")));
    updateVm(
        event.entityId(),
        vm -> {
          if (nodeId != null) {
            vm.setNodeId(nodeId);
          }
          log.info("Move {} of VM {} ended: {}", moveId, event.entityId(), state);
        });
    if (state == VmMove.State.DONE) {
      // Its new server may not have taken over the CPU weight and the minimum of memory.
      vmRepository.forgetTuning(event.entityId());
    }
  }

  @Transactional
  public void onIsoAttached(EntityEventMessage event) {
    UUID isoId = UUID.fromString(event.payload().get("iso_content_item_id").toString());
    updateVm(
        event.entityId(),
        vm -> {
          Set<UUID> attached = new LinkedHashSet<>(attachedIsos(vm));
          attached.add(isoId);
          vm.setAttachedIsoItemIds(new ArrayList<>(attached));
          log.info("ISO {} attached to VM {}", isoId, event.entityId());
        });
  }

  @Transactional
  public void onIsoDetached(EntityEventMessage event) {
    String deviceName = event.payload().get("device_name").toString();
    updateVm(
        event.entityId(),
        vm -> {
          if (InstallSpec.DEVICE_NAME.equals(deviceName) && vm.getInstall() != null) {
            InstallSpec install = objectMapper.readValue(vm.getInstall(), InstallSpec.class);
            vm.setInstall(
                objectMapper.writeValueAsString(new InstallSpec(null, install.answerFile())));
          }
          contentItemRepository.findAllById(attachedIsos(vm)).stream()
              .filter(iso -> iso.getMetadata() != null)
              .filter(iso -> deviceName.equals(iso.getMetadata().get("deviceName")))
              .findFirst()
              .ifPresent(
                  iso -> {
                    List<UUID> remaining = new ArrayList<>(attachedIsos(vm));
                    remaining.remove(iso.getId());
                    vm.setAttachedIsoItemIds(remaining.isEmpty() ? null : remaining);
                  });
          log.info("ISO on {} detached from VM {}", deviceName, event.entityId());
        });
  }

  /** Records what a resize applied, which after a failure can be only part of it. */
  @Transactional
  public void onResized(EntityEventMessage event) {
    Map<String, Object> payload = event.payload();
    Map<Integer, Long> disks = new LinkedHashMap<>();
    if (payload.get("disk_sizes_mb") instanceof Map<?, ?> sizes) {
      sizes.forEach(
          (slot, size) ->
              disks.put(Integer.parseInt(slot.toString()), Long.parseLong(size.toString())));
    }
    updateVm(
        event.entityId(),
        vm -> {
          ObjectNode spec = (ObjectNode) objectMapper.readTree(vm.getSpec());
          VmSpecs.applyResize(
              spec, intValue(payload.get("cpus")), intValue(payload.get("memory_mb")), disks);
          vm.setSpec(objectMapper.writeValueAsString(spec));
          vm.setReservedSpec(null);
          log.info("VM {} resized", event.entityId());
        });
  }

  /** A backup is on the hypervisor: as a new VM, or in place of what this VM was. */
  @Transactional
  public void onRestored(EntityEventMessage event) {
    Map<String, Object> payload = event.payload();
    boolean replaced = Boolean.TRUE.equals(payload.get("replaced"));
    boolean running = Boolean.TRUE.equals(payload.get("running"));
    updateVm(
        event.entityId(),
        vm -> {
          if (replaced) {
            vm.setSpec(payload.get("spec").toString());
            vm.setReservedSpec(null);
            snapshotRepository.deleteAllByVmId(vm.getId());
          } else {
            vm.setExternalId(payload.get("external_id").toString());
            if (payload.get("node_id") != null) {
              vm.setNodeId(UUID.fromString(payload.get("node_id").toString()));
            }
          }
          vm.setStatus(running ? VmStatus.ACTIVE : VmStatus.STOPPED);
          vm.setPowerState(running ? VmPowerState.ON : VmPowerState.OFF);
          if (running) {
            vm.setStartedAt(Instant.now());
          } else {
            vm.setStoppedAt(Instant.now());
          }
          log.info("VM {} restored from a backup", event.entityId());
        });
    if (replaced) {
      vmRepository.forgetTuning(event.entityId());
    }
  }

  /** A restore over the VM failed, possibly after its disks were removed. */
  @Transactional
  public void onRestoreFailed(EntityEventMessage event) {
    Map<String, Object> payload = event.payload();
    updateVm(
        event.entityId(),
        vm -> {
          vm.setReservedSpec(null);
          if (Boolean.TRUE.equals(payload.get("snapshots_deleted"))) {
            snapshotRepository.deleteAllByVmId(vm.getId());
          }
          if (Boolean.TRUE.equals(payload.get("changed"))) {
            vm.setStatus(VmStatus.ERROR);
          }
          log.warn("Restore over VM {} failed", event.entityId());
        });
  }

  @Transactional
  public void onBackupFinished(EntityEventMessage event) {
    publishBackup(VmBackupEvent.Kind.MADE, event);
  }

  @Transactional
  public void onBackupDeleted(EntityEventMessage event) {
    publishBackup(VmBackupEvent.Kind.DELETED, event);
  }

  private void publishBackup(VmBackupEvent.Kind kind, EntityEventMessage event) {
    Map<String, Object> payload = event.payload();
    eventPublisher.publishEvent(
        new VmBackupEvent(
            kind,
            event.entityId(),
            UUID.fromString(payload.get("backup_id").toString()),
            text(payload.get("volume")),
            payload.get("size_bytes") instanceof Number size ? size.longValue() : null,
            payload.get("made_at") == null
                ? null
                : Instant.parse(payload.get("made_at").toString()),
            text(payload.get("error"))));
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  @Transactional
  public void onSnapshotCreated(EntityEventMessage event) {
    snapshotRepository
        .findById(snapshotId(event))
        .ifPresent(
            snapshot -> {
              snapshot.setComplete(true);
              snapshot.setStatus(VmSnapshotStatus.AVAILABLE);
              snapshotRepository.save(snapshot);
            });
  }

  @Transactional
  public void onSnapshotCreateFailed(EntityEventMessage event) {
    setSnapshotStatus(event, VmSnapshotStatus.ERROR);
  }

  @Transactional
  public void onSnapshotDeleted(EntityEventMessage event) {
    snapshotRepository.findById(snapshotId(event)).ifPresent(snapshotRepository::delete);
  }

  @Transactional
  public void onSnapshotDeleteFailed(EntityEventMessage event) {
    snapshotRepository
        .findById(snapshotId(event))
        .ifPresent(
            snapshot -> {
              snapshot.setStatus(
                  snapshot.isComplete() ? VmSnapshotStatus.AVAILABLE : VmSnapshotStatus.ERROR);
              snapshotRepository.save(snapshot);
            });
  }

  /** The VM is again what it was when the snapshot was taken. */
  @Transactional
  public void onSnapshotReverted(EntityEventMessage event) {
    VmSnapshotEntity snapshot = snapshotRepository.findById(snapshotId(event)).orElse(null);
    if (snapshot == null) {
      log.warn("Snapshot of VM {} not found after a revert", event.entityId());
      return;
    }
    boolean running = VmPowerState.ON.name().equals(event.payload().get("power_state"));
    updateVm(
        event.entityId(),
        vm -> {
          vm.setSpec(withDevicesOf(vm, snapshot.getVmSpec()));
          vm.setReservedSpec(null);
          vm.setAttachedIsoItemIds(
              snapshot.getAttachedIsoItemIds() == null
                  ? null
                  : new ArrayList<>(snapshot.getAttachedIsoItemIds()));
          vm.setInstall(snapshot.getInstall());
          vm.setStatus(running ? VmStatus.ACTIVE : VmStatus.STOPPED);
          vm.setPowerState(running ? VmPowerState.ON : VmPowerState.OFF);
          if (running) {
            vm.setStartedAt(Instant.now());
          } else {
            vm.setStoppedAt(Instant.now());
          }
          log.info("VM {} reverted to snapshot {}", event.entityId(), snapshot.getId());
        });
    vmRepository.forgetTuning(event.entityId());
    snapshot.setStatus(VmSnapshotStatus.AVAILABLE);
    snapshotRepository.save(snapshot);
  }

  /** The VM keeps its devices, because the ones of the snapshot can be with another VM now. */
  private String withDevicesOf(VmEntity vm, String snapshotSpec) {
    ObjectNode spec = (ObjectNode) objectMapper.readTree(snapshotSpec);
    VmSpecs.copyDevices(objectMapper.readTree(vm.getSpec()), spec);
    return objectMapper.writeValueAsString(spec);
  }

  @Transactional
  public void onSnapshotRevertFailed(EntityEventMessage event) {
    updateVm(event.entityId(), vm -> vm.setReservedSpec(null));
    setSnapshotStatus(event, VmSnapshotStatus.AVAILABLE);
  }

  private void setSnapshotStatus(EntityEventMessage event, VmSnapshotStatus status) {
    snapshotRepository
        .findById(snapshotId(event))
        .ifPresent(
            snapshot -> {
              snapshot.setStatus(status);
              snapshotRepository.save(snapshot);
            });
  }

  private static UUID snapshotId(EntityEventMessage event) {
    return UUID.fromString(event.payload().get("snapshot_id").toString());
  }

  private static Integer intValue(Object value) {
    return value == null ? null : Integer.valueOf(value.toString());
  }

  @Transactional
  public void onDeviceChanged(EntityEventMessage event) {
    finishDeviceChange(event, true);
  }

  @Transactional
  public void onDeviceChangeFailed(EntityEventMessage event) {
    finishDeviceChange(event, false);
  }

  /** The VM's status is left alone: a failed hardware change leaves the VM as it was. */
  private void finishDeviceChange(EntityEventMessage event, boolean succeeded) {
    String kind = event.payload().get("device_kind").toString();
    boolean adding = "add".equals(event.payload().get("action").toString());
    int slot = Integer.parseInt(event.payload().get("slot").toString());
    updateVm(
        event.entityId(),
        vm -> {
          VmSpec spec = objectMapper.readValue(vm.getSpec(), VmSpec.class);
          // The device stays when it was added, or could not be removed.
          boolean keep = adding == succeeded;
          if (VmDevices.DEVICE.equals(kind)) {
            placement.finish(vm.getId(), slot, keep, intValue(event.payload().get("number")));
            spec.setDevices(placement.specDevices(vm.getId()));
          } else {
            VmDevices.finish(spec, kind, slot, keep);
          }
          vm.setSpec(objectMapper.writeValueAsString(spec));
          if (VmDevices.NIC.equals(kind)) {
            vm.setSubnetId(VmDevices.firstSubnet(spec));
          }
          log.info(
              "VM {} {} {} in slot {}: {}",
              event.entityId(),
              adding ? "add" : "remove",
              kind,
              slot,
              succeeded ? "done" : "failed");
        });
  }

  @Transactional
  public void onCustomizationUpdate(EntityEventMessage event) {
    updateVm(
        event.entityId(),
        vm -> {
          // Update customizationStatus JSON from the payload
          Object statusJson = event.payload().get("customizationStatus");
          if (statusJson != null) {
            vm.setCustomizationStatus(statusJson.toString());
          }
          // On COMPLETE / FAILED: also update IP + hostname if provided, clear seed path
          String phase =
              event.payload().containsKey("customizationPhase")
                  ? event.payload().get("customizationPhase").toString()
                  : null;
          if ("COMPLETE".equals(phase) || "FAILED".equals(phase) || "UNCONFIRMED".equals(phase)) {
            vm.setCustomizationSeedPath(null);
          }
          if ("COMPLETE".equals(phase)) {
            Object ips = event.payload().get("ip_addresses");
            if (ips instanceof List<?> list && !list.isEmpty()) {
              vm.setIpAddresses(list.stream().map(Object::toString).toList());
            }
            Object hostname = event.payload().get("hostname");
            if (hostname != null) vm.setHostname(hostname.toString());
          }
          log.info("VM {} customization update: phase={}", event.entityId(), phase);
        });
  }

  // ── private ───────────────────────────────────────────────────────────────

  private static List<UUID> attachedIsos(VmEntity vm) {
    return vm.getAttachedIsoItemIds() == null ? List.of() : vm.getAttachedIsoItemIds();
  }

  private void updateVm(UUID vmId, VmUpdater updater) {
    VmEntity vm = vmRepository.findById(vmId).orElse(null);
    if (vm == null) {
      log.warn("VM {} not found for entity event — skipping update", vmId);
      return;
    }
    VmStatus status = vm.getStatus();
    List<String> addresses = vm.getIpAddresses();
    updater.update(vm);
    Instant now = Instant.now();
    vm.setUpdatedAt(now);
    vmRepository.save(vm);
    // Floating IPs follow the VM address, and load balancers skip VMs that are not running.
    if (vm.getStatus() != status || !Objects.equals(vm.getIpAddresses(), addresses)) {
      reconcileEdge(vm);
    }
    eventPublisher.publishEvent(VmChangedEvent.of(vm, now));
  }

  private void reconcileEdge(VmEntity vm) {
    if (edgeReconcileTriggers == null || subnetRepository == null || vm.getSubnetId() == null) {
      return;
    }
    subnetRepository
        .findById(vm.getSubnetId())
        .map(subnet -> subnet.getVpc())
        .filter(vpc -> vpc != null && vpc.getId() != null)
        .ifPresent(vpc -> edgeReconcileTriggers.afterChange(vpc.getId()));
  }

  @FunctionalInterface
  private interface VmUpdater {
    void update(VmEntity vm);
  }
}
