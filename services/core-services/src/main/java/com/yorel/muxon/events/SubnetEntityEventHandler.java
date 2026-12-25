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

import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.model.SubnetEntity.SubnetStatus;
import com.yorel.muxon.db.repository.SubnetRbacRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.providers.network.EdgeReconcileTriggers;
import com.yorel.muxon.spi.queue.EntityEventMessage;
import com.yorel.muxon.spi.queue.NetworkQueuePayloadKeys;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles entity events for subnet entities. Owns every {@code subnet}-row state transition that
 * follows worker-reported provider results.
 *
 * <p>All handlers are idempotent: repeated or reordered deliveries converge (provisioned on an
 * already-ACTIVE row adopts the handle only when previously absent; deleted on a missing row is a
 * no-op).
 */
@Component
public class SubnetEntityEventHandler {

  private static final Logger log = LoggerFactory.getLogger(SubnetEntityEventHandler.class);

  private final SubnetRepository subnetRepository;
  private final SubnetRbacRepository subnetRbacRepository;

  @Autowired(required = false)
  private EdgeReconcileTriggers edgeReconcileTriggers;

  public SubnetEntityEventHandler(
      SubnetRepository subnetRepository, SubnetRbacRepository subnetRbacRepository) {
    this.subnetRepository = subnetRepository;
    this.subnetRbacRepository = subnetRbacRepository;
  }

  /** Provider segment realized: {@code PENDING/ERROR → ACTIVE} with the provider handle. */
  @Transactional
  public void onProvisioned(EntityEventMessage event) {
    SubnetEntity subnet = find(event);
    if (subnet == null) {
      return;
    }
    Object handle = event.payload().get(NetworkQueuePayloadKeys.PROVIDER_HANDLE);
    if (handle != null && !handle.toString().isBlank()) {
      if (subnet.getProviderHandle() == null
          || !subnet.getProviderHandle().equals(handle.toString())) {
        subnet.setProviderHandle(handle.toString());
      }
    }
    subnet.setStatus(SubnetStatus.ACTIVE);
    subnetRepository.save(subnet);
    // The edge node only serves active subnets, so a new one has to be announced.
    if (edgeReconcileTriggers != null && subnet.getVpc() != null) {
      edgeReconcileTriggers.afterChange(subnet.getVpc().getId());
    }
    log.info("Subnet {} provisioned: handle={}", event.entityId(), subnet.getProviderHandle());
  }

  /** Provider provisioning failed terminally: row stays for operator inspection as ERROR. */
  @Transactional
  public void onProvisioningFailed(EntityEventMessage event) {
    SubnetEntity subnet = find(event);
    if (subnet == null) {
      return;
    }
    subnet.setStatus(SubnetStatus.ERROR);
    subnetRepository.save(subnet);
    log.warn(
        "Subnet {} provisioning failed: {}",
        event.entityId(),
        event.payload().get(NetworkQueuePayloadKeys.ERROR_MESSAGE));
  }

  /**
   * Provider cleanup confirmed: removes control-plane state. Control-plane rows are deleted only
   * here — never before the worker confirms provider cleanup.
   */
  @Transactional
  public void onDeleted(EntityEventMessage event) {
    UUID subnetId = event.entityId();
    if (!subnetRepository.existsById(subnetId)) {
      log.info("Subnet {} already removed; delete event is a no-op", subnetId);
      return;
    }
    subnetRbacRepository.deleteAll(subnetRbacRepository.findBySubnetId(subnetId));
    subnetRepository.deleteById(subnetId);
    log.info("Subnet {} removed after confirmed provider cleanup", subnetId);
  }

  /** Provider cleanup failed terminally: row stays as ERROR for operator recovery. */
  @Transactional
  public void onDeletionFailed(EntityEventMessage event) {
    SubnetEntity subnet = find(event);
    if (subnet == null) {
      return;
    }
    subnet.setStatus(SubnetStatus.ERROR);
    subnetRepository.save(subnet);
    log.warn(
        "Subnet {} deletion failed: {}",
        event.entityId(),
        event.payload().get(NetworkQueuePayloadKeys.ERROR_MESSAGE));
  }

  private SubnetEntity find(EntityEventMessage event) {
    return subnetRepository.findById(event.entityId()).orElse(null);
  }
}
