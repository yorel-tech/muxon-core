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

import com.yorel.muxon.db.queue.Interruptions;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Takes a VM number for a new VM. Proxmox only reports the lowest free number and holds it once the
 * create request is in, so VMs built side by side would ask for the same one. Asking and requesting
 * happen one at a time per cluster in this process. Other orchestrators and other clients can still
 * take the number in between. The next try then uses a number a little higher than the lowest, so
 * that two orchestrators do not keep racing for the same one.
 */
final class ProxmoxVmidClaim {

  private static final int ATTEMPTS = 10;
  private static final int SPREAD = 50;
  private static final Map<String, Object> CLUSTERS = new ConcurrentHashMap<>();

  record Claimed<T>(int vmid, T result) {}

  interface NextId {
    int get() throws Exception;
  }

  interface Create<T> {
    T request(int vmid) throws Exception;
  }

  private ProxmoxVmidClaim() {}

  /**
   * @param held numbers that must not be used although they are free, because backups of an earlier
   *     VM with that number still exist
   */
  static <T> Claimed<T> claim(String cluster, Set<Integer> held, NextId nextId, Create<T> create)
      throws Exception {
    synchronized (CLUSTERS.computeIfAbsent(cluster, key -> new Object())) {
      int free = nextId.get();
      int vmid = skipHeld(free, held);
      for (int attempt = 1; ; attempt++) {
        try {
          return new Claimed<>(vmid, create.request(vmid));
        } catch (Exception e) {
          // Progress could not be stored. Proxmox may have accepted the request already, and then
          // the free number has changed because of this very VM.
          Interruptions.rethrow(e);
          int nowFree = nextId.get();
          boolean taken = nowFree != free || isTaken(e);
          if (attempt == ATTEMPTS || !taken) {
            throw e;
          }
          free = nowFree;
          vmid = skipHeld(free + ThreadLocalRandom.current().nextInt(1, SPREAD), held);
        }
      }
    }
  }

  private static int skipHeld(int vmid, Set<Integer> held) {
    int next = vmid;
    while (held.contains(next)) {
      next++;
    }
    return next;
  }

  private static boolean isTaken(Exception e) {
    return e.getMessage() != null && e.getMessage().contains("already exists");
  }
}
