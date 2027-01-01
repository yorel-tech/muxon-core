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

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.queue.Interruptions;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Polls the {@link EntityEventQueue} and routes each event to the appropriate entity handler.
 *
 * <p>This is the <strong>only</strong> component in {@code core-services} that updates entity
 * tables in response to worker-reported state changes. Previously this was done by the
 * orchestrator's legacy VM polling path via direct {@code vmRepository.save()} calls — that
 * violation is now removed.
 *
 * <p>Entity state machine transitions (e.g. VM PENDING → ACTIVE) happen exclusively here.
 */
@Service
public class EntityEventProcessor {

  private static final Logger log = LoggerFactory.getLogger(EntityEventProcessor.class);
  private static final int POLL_BATCH = 50;

  @Autowired private EntityEventQueue entityEventQueue;

  @Autowired private TransactionOperations transactions;

  @Autowired private VmEntityEventHandler vmEventHandler;

  @Autowired private ContentLibraryEntityEventHandler contentLibraryEntityEventHandler;

  @Autowired private SubnetEntityEventHandler subnetEventHandler;

  /** Each poll returns the next event of each resource, so it polls until none is left. */
  @Scheduled(fixedDelay = 2000)
  public void processEntityEvents() {
    List<EntityEventMessage> events;
    while (!(events = entityEventQueue.pollEntityEvents(POLL_BATCH)).isEmpty()) {
      log.debug("Processing {} entity event(s)", events.size());
      events.forEach(this::process);
    }
  }

  private void process(EntityEventMessage event) {
    try {
      transactions.executeWithoutResult(
          tx -> {
            dispatch(event);
            entityEventQueue.markProcessed(event);
          });
    } catch (Exception ex) {
      try {
        Interruptions.rethrow(ex);
        log.error(
            "Failed to process entity event {} (type={}): {}",
            event.id(),
            event.eventType(),
            ex.getMessage(),
            ex);
        entityEventQueue.markFailed(event, ex.getMessage());
      } catch (RuntimeException interruption) {
        log.warn(
            "Entity event {} is left for another attempt: {}",
            event.id(),
            interruption.getMessage());
      }
    }
  }

  private void dispatch(EntityEventMessage event) {
    if (event.entityType() == EntityType.VM) {
      dispatchVmEvent(event);
    } else if (event.entityType() == EntityType.CONTENT_LIBRARY) {
      dispatchContentLibraryEvent(event);
    } else if (event.entityType() == EntityType.SUBNET) {
      dispatchSubnetEvent(event);
    } else {
      log.debug("No handler for entity type {} (event {})", event.entityType(), event.eventType());
    }
  }

  private void dispatchContentLibraryEvent(EntityEventMessage event) {
    switch (event.eventType()) {
      case EntityEventTypes.CL_DISTRIBUTION_ITEM_UPDATED ->
          contentLibraryEntityEventHandler.onItemUpdated(event);
      case EntityEventTypes.CL_DISTRIBUTION_PROGRESS ->
          contentLibraryEntityEventHandler.onProgress(event);
      case EntityEventTypes.CL_DISTRIBUTION_COMPLETED ->
          contentLibraryEntityEventHandler.onCompleted(event);
      case EntityEventTypes.CL_DISTRIBUTION_FAILED ->
          contentLibraryEntityEventHandler.onFailed(event);
      default ->
          log.debug(
              "Unhandled content library event type '{}' for entity {}",
              event.eventType(),
              event.entityId());
    }
  }

  private void dispatchSubnetEvent(EntityEventMessage event) {
    switch (event.eventType()) {
      case EntityEventTypes.SUBNET_PROVISIONED -> subnetEventHandler.onProvisioned(event);
      case EntityEventTypes.SUBNET_PROVISIONING_FAILED ->
          subnetEventHandler.onProvisioningFailed(event);
      case EntityEventTypes.SUBNET_DELETED -> subnetEventHandler.onDeleted(event);
      case EntityEventTypes.SUBNET_DELETION_FAILED -> subnetEventHandler.onDeletionFailed(event);
      default ->
          log.debug(
              "Unhandled subnet event type '{}' for entity {}",
              event.eventType(),
              event.entityId());
    }
  }

  private void dispatchVmEvent(EntityEventMessage event) {
    switch (event.eventType()) {
      case EntityEventTypes.VM_CREATED -> vmEventHandler.onCreated(event);
      case EntityEventTypes.VM_CREATION_FAILED -> vmEventHandler.onCreationFailed(event);
      case EntityEventTypes.VM_POWER_ON -> vmEventHandler.onPowerOn(event);
      case EntityEventTypes.VM_POWER_OFF -> vmEventHandler.onPowerOff(event);
      case EntityEventTypes.VM_SUSPENDED -> vmEventHandler.onSuspended(event);
      case EntityEventTypes.VM_DELETED -> vmEventHandler.onDeleted(event);
      case EntityEventTypes.VM_DELETION_FAILED -> vmEventHandler.onDeletionFailed(event);
      case EntityEventTypes.VM_OPERATION_FAILED -> vmEventHandler.onOperationFailed(event);
      case EntityEventTypes.VM_MOVE_ENDED -> vmEventHandler.onMoveEnded(event);
      case EntityEventTypes.VM_ISO_ATTACHED -> vmEventHandler.onIsoAttached(event);
      case EntityEventTypes.VM_ISO_DETACHED -> vmEventHandler.onIsoDetached(event);
      case EntityEventTypes.VM_DEVICE_CHANGED -> vmEventHandler.onDeviceChanged(event);
      case EntityEventTypes.VM_DEVICE_CHANGE_FAILED -> vmEventHandler.onDeviceChangeFailed(event);
      case EntityEventTypes.VM_RESIZED -> vmEventHandler.onResized(event);
      case EntityEventTypes.VM_RESTORED -> vmEventHandler.onRestored(event);
      case EntityEventTypes.VM_RESTORE_FAILED -> vmEventHandler.onRestoreFailed(event);
      case EntityEventTypes.VM_BACKUP_FINISHED -> vmEventHandler.onBackupFinished(event);
      case EntityEventTypes.VM_BACKUP_DELETED -> vmEventHandler.onBackupDeleted(event);
      case EntityEventTypes.VM_SNAPSHOT_CREATED -> vmEventHandler.onSnapshotCreated(event);
      case EntityEventTypes.VM_SNAPSHOT_CREATE_FAILED ->
          vmEventHandler.onSnapshotCreateFailed(event);
      case EntityEventTypes.VM_SNAPSHOT_DELETED -> vmEventHandler.onSnapshotDeleted(event);
      case EntityEventTypes.VM_SNAPSHOT_DELETE_FAILED ->
          vmEventHandler.onSnapshotDeleteFailed(event);
      case EntityEventTypes.VM_SNAPSHOT_REVERTED -> vmEventHandler.onSnapshotReverted(event);
      case EntityEventTypes.VM_SNAPSHOT_REVERT_FAILED ->
          vmEventHandler.onSnapshotRevertFailed(event);
      case EntityEventTypes.VM_CUSTOMIZATION_STATUS_UPDATED,
          EntityEventTypes.VM_CUSTOMIZATION_COMPLETE,
          EntityEventTypes.VM_CUSTOMIZATION_FAILED ->
          vmEventHandler.onCustomizationUpdate(event);
      default ->
          log.debug(
              "Unhandled VM event type '{}' for entity {}", event.eventType(), event.entityId());
    }
  }
}
