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

import java.util.UUID;

/**
 * The limits of a tenant in a datacenter, and how much of them is guaranteed.
 *
 * @param maxCpus null for no limit
 * @param maxMemoryMb null for no limit
 */
public record GrantShare(
    UUID grantId, int cpuPercent, int memoryPercent, Long maxCpus, Long maxMemoryMb) {

  public static final GrantShare NONE = new GrantShare(null, 0, 0, null, null);

  /** What is guaranteed to all VMs of the tenant together. */
  public Guarantee amount() {
    return new Guarantee(
        maxCpus == null ? 0 : maxCpus * cpuPercent / 100.0,
        maxMemoryMb == null ? 0 : maxMemoryMb * memoryPercent / 100);
  }
}
