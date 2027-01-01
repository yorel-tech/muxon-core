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

/**
 * How the hypervisor shares a server between its VMs.
 *
 * @param cpuWeight part of the CPU time that the VM gets compared with others, from 1 to 10000, or
 *     null for the default of the hypervisor
 * @param minimumMemoryMb memory that the hypervisor cannot take back from the VM, or null for the
 *     default of the hypervisor. Only Proxmox takes memory back.
 */
public record VmTuning(Integer cpuWeight, Long minimumMemoryMb) {

  public static final VmTuning DEFAULT = new VmTuning(null, null);

  private static final String DEFAULT_KEY = "default";

  /** As it is stored with the VM it was applied to. */
  public String key() {
    return equals(DEFAULT) ? DEFAULT_KEY : "cpu=" + cpuWeight + ",memory=" + minimumMemoryMb;
  }
}
