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
package com.yorel.muxon.providers.usage;

import java.util.List;
import java.util.Locale;

/**
 * What the CPUs of a node can do.
 *
 * @param cpuSockets physical CPU sockets, or 0 when unknown
 * @param cpuVendor INTEL, AMD, or null
 * @param cpuFlags as Linux names them, or null when unknown
 * @param cpuModels that a VM on this node can have; empty when the hypervisor does not list them
 */
public record NodeHardware(
    int cpuSockets, String cpuVendor, List<String> cpuFlags, List<String> cpuModels) {

  public NodeHardware {
    cpuFlags = cpuFlags == null ? null : cpuFlags.stream().map(NodeHardware::flag).toList();
    cpuModels = cpuModels == null ? List.of() : List.copyOf(cpuModels);
  }

  /** The vendor in a name such as {@code GenuineIntel} or {@code AMD EPYC 9354}. */
  public static String vendorIn(String text) {
    String name = text == null ? "" : text.toLowerCase(Locale.ROOT);
    return name.contains("intel") ? "INTEL" : name.contains("amd") ? "AMD" : null;
  }

  /** Libvirt writes {@code sse4.1} where Linux writes {@code sse4_1}. */
  public static String flag(String name) {
    return name.trim().toLowerCase(Locale.ROOT).replace('.', '_');
  }
}
