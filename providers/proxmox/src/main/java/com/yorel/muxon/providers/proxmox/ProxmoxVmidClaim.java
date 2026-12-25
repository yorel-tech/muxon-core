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
package com.yorel.muxon.providers.proxmox;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Takes a VM number for a new VM. Proxmox only reports the lowest free number and holds it once the
 * create request is in, so VMs built side by side would ask for the same one. Asking and requesting
 * happen one at a time per cluster, and a number that someone else took in between is given up for
 * the next.
 */
final class ProxmoxVmidClaim {

  private static final int ATTEMPTS = 5;
  private static final Map<String, Object> CLUSTERS = new ConcurrentHashMap<>();

  record Claimed<T>(int vmid, T result) {}

  interface NextId {
    int get() throws Exception;
  }

  interface Create<T> {
    T request(int vmid) throws Exception;
  }

  private ProxmoxVmidClaim() {}

  static <T> Claimed<T> claim(String cluster, NextId nextId, Create<T> create) throws Exception {
    synchronized (CLUSTERS.computeIfAbsent(cluster, key -> new Object())) {
      int vmid = nextId.get();
      for (int attempt = 1; ; attempt++) {
        try {
          return new Claimed<>(vmid, create.request(vmid));
        } catch (Exception e) {
          // If the number is still the free one, something else is wrong.
          int free = nextId.get();
          if (attempt == ATTEMPTS || free == vmid) {
            throw e;
          }
          vmid = free;
        }
      }
    }
  }
}
