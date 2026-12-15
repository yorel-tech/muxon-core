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
package com.yorel.muxon.providers.network;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Picks the lowest free 802.1Q tag from a fabric VLAN pool.
 *
 * <p>Tags 1 and 4095 are never allocatable (PVE reserved). Operator exclusions and tags already
 * reserved by other owners are skipped. The unique constraint on {@code
 * provider_network_allocation} is the race guard; this class only chooses a candidate.
 */
public final class VlanPoolAllocator {

  public static final int MIN_ALLOCATABLE = 2;
  public static final int MAX_ALLOCATABLE = 4094;

  private VlanPoolAllocator() {}

  /**
   * Lowest free tag in {@code [start, end]}, excluding reserved and in-use values.
   *
   * @throws IllegalStateException when the pool has no remaining tag
   * @throws IllegalArgumentException when the pool itself is unusable
   */
  public static int nextAvailable(
      int start, int end, Collection<Integer> excluded, Collection<Integer> used) {
    if (start > end) {
      throw new IllegalArgumentException("VLAN pool start " + start + " is above end " + end);
    }
    int low = Math.max(start, MIN_ALLOCATABLE);
    int high = Math.min(end, MAX_ALLOCATABLE);
    if (low > high) {
      throw new IllegalStateException(
          "VLAN pool "
              + start
              + "-"
              + end
              + " has no allocatable tags"
              + " (1 and 4095 are reserved)");
    }
    Set<Integer> blocked = new HashSet<>();
    if (excluded != null) {
      blocked.addAll(excluded);
    }
    if (used != null) {
      blocked.addAll(used);
    }
    for (int tag = low; tag <= high; tag++) {
      if (!blocked.contains(tag)) {
        return tag;
      }
    }
    throw new IllegalStateException(
        "VLAN pool "
            + start
            + "-"
            + end
            + " is exhausted ("
            + blocked.size()
            + " tags reserved or excluded)");
  }
}
