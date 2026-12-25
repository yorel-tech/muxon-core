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

import com.yorel.muxon.db.model.FloatingIpEntity;
import java.time.Instant;
import java.util.UUID;

/**
 * A tenant got a floating IP or gave it back. Published inside the transaction that does so; see
 * {@link VmChangedEvent} for how to listen.
 *
 * @param allocated {@code false} once the tenant has released the address
 */
public record FloatingIpChangedEvent(
    UUID floatingIpId,
    UUID tenantId,
    UUID datacenterId,
    String ipAddress,
    boolean allocated,
    Instant occurredAt) {

  public static FloatingIpChangedEvent of(FloatingIpEntity floatingIp, boolean allocated) {
    return new FloatingIpChangedEvent(
        floatingIp.getId(),
        floatingIp.getTenant().getId(),
        floatingIp.getDatacenter().getId(),
        floatingIp.getIpAddress(),
        allocated,
        Instant.now());
  }
}
