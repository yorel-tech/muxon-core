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

import tools.jackson.databind.JsonNode;

/**
 * What a VM or a tenant always gets, also when everybody is busy.
 *
 * @param cpus time of this many CPU threads
 */
public record Guarantee(double cpus, long memoryMb) {

  public static final Guarantee NONE = new Guarantee(0, 0);

  /** Fields of the compute part of a VM spec. */
  public static final String CPUS = "guaranteedCpus";

  public static final String MEMORY_MB = "guaranteedMemoryMb";

  /**
   * The guarantee of a VM: its own, which is at most its size, or else the share of its tenant.
   *
   * @param compute the part of the VM spec; may be null
   */
  public static Guarantee of(GrantShare share, int cpus, long memoryMb, JsonNode compute) {
    return of(
        share,
        cpus,
        memoryMb,
        compute != null && compute.hasNonNull(CPUS) ? compute.path(CPUS).asDouble() : null,
        compute != null && compute.hasNonNull(MEMORY_MB) ? compute.path(MEMORY_MB).asLong() : null);
  }

  /**
   * @param ownCpus null for the share of the tenant
   * @param ownMemoryMb null for the share of the tenant
   */
  public static Guarantee of(
      GrantShare share, int cpus, long memoryMb, Double ownCpus, Long ownMemoryMb) {
    return new Guarantee(
        ownCpus != null ? Math.min(cpus, ownCpus) : cpus * share.cpuPercent() / 100.0,
        ownMemoryMb != null
            ? Math.min(memoryMb, ownMemoryMb)
            : memoryMb * share.memoryPercent() / 100);
  }

  public Guarantee plus(Guarantee other) {
    return new Guarantee(cpus + other.cpus, memoryMb + other.memoryMb);
  }

  public Guarantee minus(Guarantee other) {
    return new Guarantee(cpus - other.cpus, memoryMb - other.memoryMb);
  }

  /** The larger of each. */
  public Guarantee or(Guarantee other) {
    return new Guarantee(Math.max(cpus, other.cpus), Math.max(memoryMb, other.memoryMb));
  }
}
