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

import com.yorel.muxon.providers.usage.NodeHardware;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * A CPU type that a VM asks for.
 *
 * @param model what the hypervisor calls it
 * @param flags the CPU flags that a node needs
 * @param vendor INTEL, AMD, or null for either
 */
public record CpuNeed(String name, String model, Set<String> flags, String vendor) {

  /**
   * Whether a node can run it. A node whose CPU is not known does not fit, unless the type asks for
   * nothing.
   */
  public boolean fits(String nodeVendor, Collection<String> nodeFlags) {
    if (vendor != null && !vendor.equals(nodeVendor)) {
      return false;
    }
    if (flags.isEmpty()) {
      return true;
    }
    return nodeFlags != null
        && new HashSet<>(nodeFlags).containsAll(flags.stream().map(NodeHardware::flag).toList());
  }
}
