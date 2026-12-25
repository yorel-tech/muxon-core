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
 * The rules that leases follow. Core has none: a lease is optional, may have any length and never
 * deletes anything. An edition with rules of its own provides a bean of this type.
 */
public interface LeasePolicy {

  /** The policy of Core. */
  LeasePolicy NONE = new LeasePolicy() {};

  /**
   * The expiry date of a VM or stack that is being created.
   *
   * @param requested the date the user asked for, or null
   * @return the date to use, or null for no lease
   * @throws org.springframework.web.server.ResponseStatusException when the rules refuse the date
   */
  default Instant onCreate(LeaseTarget.Kind kind, UUID tenantId, Instant requested, Instant now) {
    return requested;
  }

  /**
   * Checks a change that a user makes to an existing VM or stack.
   *
   * @param current the lease before the change, or null
   * @param requested the new date, or null to remove the lease
   * @throws org.springframework.web.server.ResponseStatusException when the rules refuse it
   */
  default void checkChange(LeaseTarget target, Lease current, Instant requested, Instant now) {}

  /** When the VM or the stack's VMs are deleted, or null for never. */
  default Instant deletesAt(Lease lease) {
    return null;
  }

  /** Whether VMs may be stopped and deleted now. While this is false, leases only show dates. */
  default boolean isEnforced() {
    return true;
  }
}
