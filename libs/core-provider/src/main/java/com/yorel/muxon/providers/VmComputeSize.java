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
package com.yorel.muxon.providers;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * CPU and memory size of a VM, read from the {@code compute} part of its spec.
 *
 * @param nestedVirtualization whether the VM must be able to run virtual machines of its own
 */
public record VmComputeSize(int cpus, int memoryMb, boolean nestedVirtualization) {

  // Used for specs stored without a size.
  private static final int DEFAULT_CPUS = 2;
  private static final int DEFAULT_MEMORY_MB = 2048;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * @param specJson the VM spec as stored on the VM; may be null or blank
   * @throws IllegalArgumentException if the spec is not JSON or its size is not positive
   */
  public static VmComputeSize fromSpec(String specJson) {
    JsonNode compute = readSpec(specJson).path("compute");
    int cpus = compute.path("cpus").asInt(DEFAULT_CPUS);
    int memoryMb = compute.path("memorySizeMb").asInt(DEFAULT_MEMORY_MB);
    if (cpus < 1 || memoryMb < 1) {
      throw new IllegalArgumentException(
          "VM size must be positive: " + cpus + " CPUs, " + memoryMb + " MB");
    }
    return new VmComputeSize(cpus, memoryMb, compute.path("nestedVirtualization").asBoolean(false));
  }

  static JsonNode readSpec(String specJson) {
    try {
      return JSON.readTree(specJson == null || specJson.isBlank() ? "{}" : specJson);
    } catch (JacksonException e) {
      throw new IllegalArgumentException("VM spec is not valid JSON: " + e.getMessage(), e);
    }
  }
}
