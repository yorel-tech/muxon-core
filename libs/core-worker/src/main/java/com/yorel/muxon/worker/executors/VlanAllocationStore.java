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

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Persistence seam for {@link VlanReservationService}. Insert must be atomic: a lost race returns
 * {@code false} or throws a constraint-violation exception so the caller can adopt or retry.
 */
public interface VlanAllocationStore {

  Optional<Integer> findOwnerVlan(UUID fabricNetworkId, UUID ownerId);

  Set<Integer> usedVlans(UUID fabricNetworkId);

  /**
   * Inserts a {@code RESERVED} row. {@code false} means another writer took the tag or the owner.
   */
  boolean insertReserved(UUID fabricNetworkId, UUID ownerId, int vlan);

  void updateStatus(UUID fabricNetworkId, UUID ownerId, String status);

  /** No-op when the owner has no row. */
  void delete(UUID fabricNetworkId, UUID ownerId);
}
