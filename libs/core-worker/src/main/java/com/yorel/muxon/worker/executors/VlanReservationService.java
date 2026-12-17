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

import com.yorel.muxon.providers.network.VlanPoolAllocator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Transactional VLAN reservation for bridge/VLAN fabrics.
 *
 * <p>A repeated reserve for the same subnet adopts the existing tag (retry after a lost success).
 * Concurrent reserves of one tag collide on the unique constraint; the loser re-reads and either
 * adopts (same owner) or picks the next free tag. Exhausted pools fail terminally.
 */
@Service
public class VlanReservationService {

  public static final String STATUS_RESERVED = "RESERVED";
  public static final String STATUS_ACTIVE = "ACTIVE";

  private static final int MAX_RACE_RETRIES = 8;

  private final VlanAllocationStore store;

  public VlanReservationService(VlanAllocationStore store) {
    if (store == null) {
      throw new IllegalArgumentException("VlanAllocationStore is required");
    }
    this.store = store;
  }

  /** Returns the tag reserved for {@code ownerId}, adopting one that already exists. */
  public int reserveOrAdopt(
      UUID fabricNetworkId, UUID ownerId, int poolStart, int poolEnd, List<Integer> excluded) {
    Optional<Integer> existing = store.findOwnerVlan(fabricNetworkId, ownerId);
    if (existing.isPresent()) {
      return existing.get();
    }
    for (int attempt = 0; attempt < MAX_RACE_RETRIES; attempt++) {
      int candidate =
          VlanPoolAllocator.nextAvailable(
              poolStart, poolEnd, excluded, store.usedVlans(fabricNetworkId));
      try {
        if (store.insertReserved(fabricNetworkId, ownerId, candidate)) {
          return candidate;
        }
      } catch (DataIntegrityViolationException ignored) {
        // Unique constraint: another transaction won this tag or this owner.
      }
      Optional<Integer> adopted = store.findOwnerVlan(fabricNetworkId, ownerId);
      if (adopted.isPresent()) {
        return adopted.get();
      }
    }
    throw new IllegalStateException(
        "VLAN reservation for subnet " + ownerId + " lost the allocation race repeatedly");
  }

  public void activate(UUID fabricNetworkId, UUID ownerId) {
    store.updateStatus(fabricNetworkId, ownerId, STATUS_ACTIVE);
  }

  public void release(UUID fabricNetworkId, UUID ownerId) {
    store.delete(fabricNetworkId, ownerId);
  }
}
