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
import com.yorel.muxon.db.model.VmEntity;
import java.time.Instant;
import java.util.UUID;

/**
 * A VM as it is after Muxon recorded what a worker did to it: created, resized, started, stopped,
 * deleted, or anything else that changed its row. Published as a Spring application event inside
 * the transaction that saves the VM.
 *
 * <p>This is the extension point for code that follows VMs, such as the usage records of the
 * enterprise edition. Listen with {@code @TransactionalEventListener}, which runs after the commit,
 * and write in a transaction of your own: a listener that fails then cannot undo the VM change. An
 * event is lost when the process stops between the commit and the listener, so a listener that must
 * not miss a change needs a periodic check too.
 *
 * @param externalId the VM's ID on the hypervisor; {@code null} while it does not exist there
 * @param spec the VM's size and devices, as JSON of the API's {@code VmSpec}
 */
public record VmChangedEvent(
    UUID vmId,
    UUID tenantDatacenterGrantId,
    UUID stackId,
    String name,
    VmStatus status,
    VmPowerState powerState,
    String externalId,
    String spec,
    Instant occurredAt) {

  public static VmChangedEvent of(VmEntity vm, Instant occurredAt) {
    return new VmChangedEvent(
        vm.getId(),
        vm.getTenantDatacenterGrantId(),
        vm.getStackId(),
        vm.getName(),
        vm.getStatus(),
        vm.getPowerState(),
        vm.getExternalId(),
        vm.getSpec(),
        occurredAt);
  }
}
