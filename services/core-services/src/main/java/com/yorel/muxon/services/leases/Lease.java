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
package com.yorel.muxon.services.leases;

import java.time.Instant;
import java.util.UUID;

/**
 * The expiry date of a VM or a stack.
 *
 * @param setAt when the date was last set
 * @param setBy who set it last ({@code idp_users.id}), or null when that is unknown
 * @param renewals how often the date was moved later
 */
public record Lease(
    UUID id,
    LeaseTarget target,
    Instant expiresAt,
    Instant setAt,
    UUID setBy,
    int renewals,
    Instant createdAt) {

  public boolean isExpired(Instant now) {
    return !expiresAt.isAfter(now);
  }
}
