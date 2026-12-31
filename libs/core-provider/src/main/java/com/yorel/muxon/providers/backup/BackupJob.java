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
package com.yorel.muxon.providers.backup;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A scheduled backup job of the hypervisor.
 *
 * @param schedule in the format of the hypervisor
 * @param vmids the VMs it backs up, in order; empty when it selects them in another way
 * @param all whether it backs up every guest except {@code excluded}
 * @param pool the pool whose guests it backs up, or null
 * @param retention how many backups it keeps, by {@code last}, {@code daily} and so on; null when
 *     it leaves that to the storage
 * @param fleecingStorage where it keeps data that the VM overwrites during the backup, or null
 * @param standard whether everything else is set as Muxon sets it
 */
public record BackupJob(
    String id,
    boolean enabled,
    String schedule,
    String storage,
    List<Integer> vmids,
    boolean all,
    List<Integer> excluded,
    String pool,
    Map<String, Integer> retention,
    String fleecingStorage,
    String comment,
    boolean standard) {

  public BackupJob {
    vmids = vmids.stream().distinct().sorted().toList();
    excluded = excluded.stream().distinct().sorted().toList();
    retention = retention == null || retention.isEmpty() ? null : new TreeMap<>(retention);
  }

  /** A job as Muxon creates it. */
  public static BackupJob of(
      String id,
      String schedule,
      String storage,
      List<Integer> vmids,
      Map<String, Integer> retention,
      String fleecingStorage,
      String comment) {
    return new BackupJob(
        id,
        true,
        schedule,
        storage,
        vmids,
        false,
        List.of(),
        null,
        retention,
        fleecingStorage,
        comment,
        true);
  }

  public boolean isMuxons() {
    return id != null && id.startsWith(BackupProvider.JOB_PREFIX);
  }
}
