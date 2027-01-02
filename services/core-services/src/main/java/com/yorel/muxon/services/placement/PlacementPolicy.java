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
package com.yorel.muxon.services.placement;

import java.util.UUID;

/**
 * Lets VMs, compute profiles and blueprints name a CPU type or PCI devices. Only the Enterprise
 * edition has one. Core follows the rules when it chooses a node.
 */
public interface PlacementPolicy {

  /**
   * Called before a PCI device type is created, changed or deleted.
   *
   * @throws RuntimeException if the edition does not allow changes now
   */
  default void requirePciTypeChange() {}

  /** Whether the caller may see placement policies and which VMs break them. */
  default boolean maySeePolicies() {
    return false;
  }

  /**
   * Not called by Core, which checks the permission itself.
   *
   * @deprecated for Enterprise builds that still have placement groups of their own
   */
  @Deprecated(forRemoval = true)
  default void requireGroupAccess(UUID tenantId) {}
}
