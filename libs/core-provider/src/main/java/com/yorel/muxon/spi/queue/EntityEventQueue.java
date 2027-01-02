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
package com.yorel.muxon.spi.queue;

import com.yorel.muxon.api.model.EntityType;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Transport-agnostic port for entity state events flowing from the worker to core-services.
 *
 * <p>OSS: backed by the {@code orchestrator_queue} table (ENTITY_EVENT category) in {@code
 * DbEntityEventQueue}.
 *
 * <p>Enterprise: replaced by a Kafka implementation in muxon-nexus via
 * {@code @ConditionalOnMissingBean}.
 *
 * <p>Event type naming: {@code <entity>.<action>} — e.g. {@code vm.created}, {@code vm.power.on}.
 * See {@link EntityEventTypes} for well-known constants.
 */
public interface EntityEventQueue {

  /**
   * Publish an entity state change event (called by the worker after a successful provider
   * operation).
   *
   * @param entityType type of entity affected (VM, NODE, etc.)
   * @param entityId ID of the affected entity in core-services DB
   * @param eventType e.g. {@code "vm.created"}, {@code "vm.power.on"}
   * @param taskId the task that produced this event (may be null)
   * @param payload additional context (external_id, ip_addresses, etc.)
   */
  void publishEntityEvent(
      EntityType entityType,
      UUID entityId,
      String eventType,
      UUID taskId,
      Map<String, Object> payload);

  /**
   * Poll for pending entity events. An event is claimed for one caller, and only after the earlier
   * events of the same resource have been handled.
   *
   * @param limit maximum number of events to return
   */
  List<EntityEventMessage> pollEntityEvents(int limit);

  /**
   * Marks an event as processed. Joins the caller's transaction, so that it is stored together with
   * what the event changed.
   *
   * @throws ClaimLostException when another copy has taken the event over
   */
  default void markProcessed(EntityEventMessage event) {
    markProcessed(event.id());
  }

  /**
   * Marks an event as failed with an error description.
   *
   * @throws ClaimLostException when another copy has taken the event over
   */
  default void markFailed(EntityEventMessage event, String error) {
    markFailed(event.id(), error);
  }

  /** For queues whose claims do not expire. */
  default void markProcessed(UUID eventId) {
    throw new UnsupportedOperationException("This queue needs the claimed event");
  }

  /** For queues whose claims do not expire. */
  default void markFailed(UUID eventId, String error) {
    throw new UnsupportedOperationException("This queue needs the claimed event");
  }

  /** Well-known entity event type constants. */
  interface EntityEventTypes {
    // VM events
    String VM_CREATED = "vm.created";
    String VM_CREATION_FAILED = "vm.creation.failed";
    String VM_POWER_ON = "vm.power.on";
    String VM_POWER_OFF = "vm.power.off";
    String VM_SUSPENDED = "vm.suspended";
    String VM_DELETED = "vm.deleted";
    String VM_DELETION_FAILED = "vm.deletion.failed";
    String VM_OPERATION_FAILED = "vm.operation.failed";

    /** A move is over, whether it worked or not. */
    String VM_MOVE_ENDED = "vm.move.ended";

    String VM_ISO_ATTACHED = "vm.iso.attached";
    String VM_ISO_DETACHED = "vm.iso.detached";
    String VM_DEVICE_CHANGED = "vm.device.changed";
    String VM_DEVICE_CHANGE_FAILED = "vm.device.change_failed";
    String VM_RESIZED = "vm.resized";
    String VM_BACKUP_FINISHED = "vm.backup.finished";
    String VM_BACKUP_DELETED = "vm.backup.deleted";
    String VM_RESTORED = "vm.restored";
    String VM_RESTORE_FAILED = "vm.restore.failed";
    String VM_SNAPSHOT_CREATED = "vm.snapshot.created";
    String VM_SNAPSHOT_CREATE_FAILED = "vm.snapshot.create_failed";
    String VM_SNAPSHOT_DELETED = "vm.snapshot.deleted";
    String VM_SNAPSHOT_DELETE_FAILED = "vm.snapshot.delete_failed";
    String VM_SNAPSHOT_REVERTED = "vm.snapshot.reverted";
    String VM_SNAPSHOT_REVERT_FAILED = "vm.snapshot.revert_failed";

    // Guest customization events
    String VM_CUSTOMIZATION_STATUS_UPDATED = "vm.customization.status_updated";
    String VM_CUSTOMIZATION_COMPLETE = "vm.customization.complete";
    String VM_CUSTOMIZATION_FAILED = "vm.customization.failed";

    // Content library distribution (replication to a datacenter)
    String CL_DISTRIBUTION_ITEM_UPDATED = "content_library_distribution.item_updated";
    String CL_DISTRIBUTION_PROGRESS = "content_library_distribution.progress";
    String CL_DISTRIBUTION_COMPLETED = "content_library_distribution.completed";
    String CL_DISTRIBUTION_FAILED = "content_library_distribution.failed";

    // Subnet lifecycle (provisioned by the worker, applied by core-services)
    String SUBNET_PROVISIONED = "subnet.provisioned";
    String SUBNET_PROVISIONING_FAILED = "subnet.provisioning.failed";
    String SUBNET_DELETED = "subnet.deleted";
    String SUBNET_DELETION_FAILED = "subnet.deletion.failed";
  }
}
