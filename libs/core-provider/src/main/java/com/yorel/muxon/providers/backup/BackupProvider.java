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

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Backs up and restores the VMs of one hypervisor cluster. VMs are named by their number there.
 *
 * <p>Core does not use this by itself: the Enterprise edition decides what is backed up and when.
 * Providers without an implementation do not support backups.
 */
public interface BackupProvider {

  /** Every job that Muxon creates has an ID that starts with this. */
  String JOB_PREFIX = "muxon-";

  List<BackupNode> nodes();

  /** Every storage of the cluster that is set up to hold backups. */
  List<BackupStorage> storages();

  /**
   * The rights that Muxon's user lacks for backups to this storage, such as {@code Sys.Modify on
   * /}. Empty when nothing is missing.
   */
  List<String> missingRights(String storage);

  /** Every scheduled backup job of the cluster, whoever created it. */
  List<BackupJob> jobs();

  /**
   * Creates the job, or changes it so that it is exactly like this one.
   *
   * @throws IllegalArgumentException when the job is not one of Muxon's or has no VM
   */
  void saveJob(BackupJob job);

  /**
   * Deletes the job if it exists.
   *
   * @throws IllegalArgumentException when the job is not one of Muxon's
   */
  void deleteJob(String jobId);

  /** The VM backups on a storage. */
  List<Backup> backups(String storage);

  /** The settings of the VM that are stored in a backup. */
  BackupContents contents(String volume);

  /** The VMs that are on the cluster now. */
  List<BackupGuest> guests();

  /** The identity that the hypervisor gave the VM, if it knows such a thing. */
  Optional<String> guestIdentity(int vmid);

  /** Backups that failed in runs that started after this. */
  List<BackupFailure> failuresSince(Instant since);

  /** Backs up one VM and waits until that is done. Other backups are not removed. */
  Backup backUp(BackupRequest request);

  /** Deletes a backup, also a protected one. Does nothing when it is gone. */
  void delete(String volume);

  /** Restores a backup into a VM that does not exist yet, and waits until that is done. */
  RestoredVm restoreAsNew(NewVmRestore request);

  /**
   * Replaces the disks, CPUs and memory of a stopped VM with those in a backup. The VM keeps its
   * name, notes, network cards and firewall rules, and loses its snapshots.
   */
  RestoredVm restoreOver(int vmid, String volume);
}
