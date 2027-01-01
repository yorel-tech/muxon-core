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
package com.yorel.muxon.db.placement;

import com.yorel.muxon.providers.VmTuning;
import java.util.List;

/**
 * How much the servers of a datacenter may give out.
 *
 * @param memoryRatio memory given to VMs for each MB there is, or null for no limit
 * @param cpuRatio virtual CPUs for each CPU thread, or null for no limit
 * @param spareNodes servers whose capacity stays free for a failure
 * @param hostMemoryMb memory that each server keeps for itself, or null for the default
 * @param shares one for each tenant with access to the datacenter
 */
public record CapacityRules(
    Double memoryRatio,
    Double cpuRatio,
    int spareNodes,
    Long hostMemoryMb,
    List<GrantShare> shares) {

  /** Everything is allowed and nothing guaranteed. */
  public static final CapacityRules NONE = new CapacityRules(null, null, 0, null, List.of());

  private static final long LEAST_HOST_MEMORY_MB = 2048;
  private static final double HOST_MEMORY_SHARE = 0.05;

  /** The memory of a server that VMs can have. */
  public long usableMemoryMb(NodeState node) {
    return Math.max(0, node.memoryMb() - keptMemoryMb(node));
  }

  private long keptMemoryMb(NodeState node) {
    return hostMemoryMb != null
        ? hostMemoryMb
        : Math.max(LEAST_HOST_MEMORY_MB, (long) (node.memoryMb() * HOST_MEMORY_SHARE));
  }

  public boolean guaranteesCpus() {
    return shares.stream().anyMatch(share -> share.cpuPercent() > 0);
  }

  public boolean guaranteesMemory() {
    return shares.stream().anyMatch(share -> share.memoryPercent() > 0);
  }

  private static final int WEIGHT_OF_GUARANTEED_CPU = 100;
  private static final int MOST_WEIGHT = 10_000;

  /**
   * What the hypervisor has to know about a VM to keep the guarantees.
   *
   * @param reclaims whether the hypervisor can take memory back from this VM
   */
  public VmTuning tuning(Guarantee guarantee, int cpus, long memoryMb, boolean reclaims) {
    // Every VM needs a weight, or those without a guarantee would have the larger default.
    Integer weight =
        guaranteesCpus()
            ? (int)
                Math.clamp(
                    Math.round(WEIGHT_OF_GUARANTEED_CPU * guarantee.cpus()) + cpus, 1, MOST_WEIGHT)
            : null;
    Long memory =
        reclaimsMemory() && reclaims ? Capacity.leastMemoryMb(memoryMb, guarantee, false) : null;
    return new VmTuning(weight, memory);
  }

  /** Whether the hypervisor takes memory back from VMs to keep the guarantees. */
  public boolean reclaimsMemory() {
    return guaranteesMemory() && memoryRatio != null && memoryRatio > 1;
  }
}
