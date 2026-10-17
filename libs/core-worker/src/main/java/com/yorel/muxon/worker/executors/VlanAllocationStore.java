/* Copyright 2026 Yorel. Licensed under the Apache License, Version 2.0. See LICENSE. */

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
