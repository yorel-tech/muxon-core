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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.backup.Backup;
import com.yorel.muxon.providers.backup.BackupContents;
import com.yorel.muxon.providers.backup.BackupFailure;
import com.yorel.muxon.providers.backup.BackupJob;
import com.yorel.muxon.providers.backup.BackupNode;
import com.yorel.muxon.providers.backup.BackupRequest;
import com.yorel.muxon.providers.backup.BackupStorage;
import com.yorel.muxon.providers.backup.NewVmRestore;
import com.yorel.muxon.providers.backup.RestoreNotStartedException;
import com.yorel.muxon.providers.backup.RestoredVm;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProxmoxBackupsTest {

  private static final String VOLUME = "nas:backup/vzdump-qemu-105-2026_12_31-02_30_00.vma.zst";
  private static final String CONFIG =
      """
      #an old note
      boot: order=scsi0
      cores: 2
      ide2: local:iso/setup.iso,media=cdrom
      memory: 4096
      meta: creation-qemu=10.1.2,ctime=1766900000,uid=abc-123
      name: web
      net0: virtio=BC:24:11:00:00:01,bridge=vmbr0
      net1: virtio=BC:24:11:00:00:02,bridge=vmbr1
      ostype: l26
      hostpci0: mapping=old-gpu,pcie=1
      usb0: mapping=old-dongle
      scsi0: local-lvm:vm-105-disk-0,size=32G
      scsi1: local-lvm:vm-105-disk-1,backup=0,size=100G
      scsi2: local-lvm:vm-105-disk-2,size=8G
      sockets: 2

      [before-update]
      cores: 64
      """;

  private FakeBackupCluster pve;
  private ProxmoxBackups backups;

  @BeforeEach
  void start() throws IOException {
    pve = new FakeBackupCluster();
    backups = pve.connect();
    pve.storage(
        "nas", "nfs", List.of("pve1", "pve2"), Map.of("server", "10.0.0.9", "export", "/b"));
    pve.backup(VOLUME, 105, FakeBackupCluster.NOW - 3600, CONFIG);
  }

  @AfterEach
  void stop() {
    pve.close();
  }

  private static BackupJob job(List<Integer> vmids, Map<String, Integer> retention) {
    return BackupJob.of("muxon-1a2b", "02:30", "nas", vmids, retention, null, "Gold");
  }

  // Jobs

  @Test
  void aJobIsReadBackAsItWasSaved() {
    BackupJob wanted = job(List.of(107, 105), Map.of("daily", 7, "weekly", 4));

    backups.saveJob(wanted);

    assertEquals(List.of(wanted), backups.jobs());
    Map<String, Object> sent = pve.jobs.get("muxon-1a2b");
    assertEquals("105,107", sent.get("vmid"));
    assertEquals("keep-daily=7,keep-weekly=4", sent.get("prune-backups"));
    assertEquals("snapshot", sent.get("mode"));
    assertEquals("1", sent.get("repeat-missed"));
    // Nodes before 9.3 refuse the whole job.
    assertFalse(sent.toString().contains("uid"), sent.toString());
  }

  @Test
  void retentionByTheStorageDeletesNothing() {
    backups.saveJob(job(List.of(105), Map.of("daily", 7)));
    backups.saveJob(job(List.of(105), null));

    Map<String, Object> sent = pve.jobs.get("muxon-1a2b");
    assertEquals("0", sent.get("remove"));
    assertFalse(sent.containsKey("prune-backups"));
    assertNull(backups.jobs().getFirst().retention());
  }

  @Test
  void proxmoxCanAnswerWithObjectsNumbersAndBooleans() {
    BackupJob wanted =
        BackupJob.of("muxon-1", "sat 03:00", "nas", List.of(5), Map.of("last", 3), "ssd", "x");
    backups.saveJob(wanted);
    Map<String, Object> saved = pve.jobs.get("muxon-1");
    saved.put("prune-backups", Map.of("keep-last", "3"));
    saved.put("fleecing", Map.of("enabled", true, "storage", "ssd"));
    saved.put("lockwait", 720);
    saved.put("repeat-missed", 1);
    saved.remove("enabled");

    assertEquals(List.of(wanted), backups.jobs());
  }

  @Test
  void whatSomebodyChangedByHandIsPutBack() {
    BackupJob wanted = job(List.of(105), Map.of("last", 3));
    backups.saveJob(wanted);
    pve.jobs.get("muxon-1a2b").putAll(Map.of("all", 1, "mode", "stop"));
    assertFalse(backups.jobs().getFirst().equals(wanted));

    backups.saveJob(wanted);

    assertEquals(List.of(wanted), backups.jobs());
    assertFalse(pve.jobs.get("muxon-1a2b").containsKey("all"));
  }

  @Test
  void aJobIsNeverWrittenWithoutVms() {
    assertThrows(
        IllegalArgumentException.class, () -> backups.saveJob(job(List.of(), Map.of("last", 1))));
    assertTrue(pve.requests.isEmpty());
  }

  @Test
  void jobsOfOthersAreReadButNotTouched() {
    pve.jobs.put(
        "backup-1",
        new LinkedHashMap<>(
            Map.of("id", "backup-1", "all", 1, "exclude", "100,101", "schedule", "21:00")));
    pve.jobs.put("old", new LinkedHashMap<>(Map.of("id", "old", "dow", "sat", "starttime", "2")));

    List<BackupJob> jobs = backups.jobs();
    assertTrue(jobs.getFirst().all());
    assertEquals(List.of(100, 101), jobs.getFirst().excluded());
    assertEquals("sat 2", jobs.getLast().schedule());
    assertFalse(jobs.getFirst().isMuxons());

    pve.requests.clear();
    assertThrows(IllegalArgumentException.class, () -> backups.deleteJob("backup-1"));
    assertTrue(pve.requests.isEmpty());
  }

  @Test
  void deletingAJobTwiceDoesNoHarm() {
    backups.saveJob(job(List.of(105), Map.of("last", 1)));
    backups.deleteJob("muxon-1a2b");
    backups.deleteJob("muxon-1a2b");

    assertEquals(1, pve.count("DELETE /cluster/backup/"));
  }

  // Cluster

  @Test
  void aNodeWithoutTheNameOfItsZoneHasAnOffset() {
    pve.times.get("pve1").put("timezone", null);
    pve.times.get("pve1").put("localtime", FakeBackupCluster.NOW + 3600 * 9);

    List<BackupNode> nodes = backups.nodes();

    assertEquals("+09:00", nodes.getFirst().zone().getId());
    assertEquals("Asia/Kolkata", nodes.getLast().zone().getId());
  }

  @Test
  void aNodeWithoutTheNameOfItsZoneIsInTheZoneOfANodeWithTheSameTime() {
    pve.times.get("pve1").put("timezone", null);
    pve.times.get("pve1").put("localtime", FakeBackupCluster.NOW + 19800);

    assertEquals(
        List.of("Asia/Kolkata", "Asia/Kolkata"),
        backups.nodes().stream().map(node -> node.zone().getId()).toList());
  }

  @Test
  void storagesSayWhoCanUseThem() {
    pve.storage("local", "dir", List.of("pve1", "pve2"), Map.of());
    pve.storage(
        "pbs", "pbs", List.of("pve2"), Map.of("server", "b", "datastore", "d", "namespace", "n"));
    pve.storage("isos", "nfs", List.of("pve1"), Map.of("content", "iso"));

    List<BackupStorage> storages = backups.storages();

    assertEquals(
        List.of("local", "nas", "pbs"), storages.stream().map(BackupStorage::name).toList());
    assertFalse(storages.get(0).shared());
    assertTrue(storages.get(1).shared());
    assertEquals(1500, storages.get(1).freeBytes());
    assertEquals(List.of("pve1"), storages.get(2).missingNodes());
    assertEquals("pbs|b|d|n", storages.get(2).location());
    assertTrue(storages.get(2).isBackupServer());
  }

  @Test
  void missingRightsAreNamedWithTheirPath() {
    pve.permissions.put(
        "/", Map.of("VM.Backup", 1, "Datastore.Allocate", 0, "Datastore.AllocateSpace", 1));

    assertEquals(
        List.of("Sys.Modify on /", "Datastore.Allocate on /storage/nas"),
        backups.missingRights("nas"));

    pve.permissions.put("/", Map.of("VM.Backup", 1, "Sys.Modify", 0));
    pve.permissions.put(
        "/storage/nas", Map.of("Datastore.Allocate", 1, "Datastore.AllocateSpace", 1));
    assertEquals(List.of(), backups.missingRights("nas"));
  }

  // Backups

  @Test
  void backupsAreListedWithoutThoseOfContainers() {
    pve.backup("nas:backup/vzdump-lxc-200-x.tar.zst", 200, 1, "");
    Map<String, Object> row = pve.backups.get(VOLUME);
    row.put("verification", Map.of("state", "failed"));
    row.put("encrypted", "aa:bb");
    row.put("protected", 1);

    List<Backup> found = backups.backups("nas");

    assertEquals(1, found.size());
    Backup backup = found.getFirst();
    assertEquals(105, backup.vmid());
    assertEquals(Instant.ofEpochSecond(FakeBackupCluster.NOW - 3600), backup.madeAt());
    assertEquals(false, backup.verified());
    assertTrue(backup.encrypted() && backup.isProtected());
  }

  @Test
  void theSettingsInABackupLeaveOutSnapshotsAndExcludedDisks() {
    BackupContents contents = backups.contents(VOLUME);

    assertEquals("web", contents.name());
    assertEquals(4, contents.cpus());
    assertEquals(4096, contents.memoryMb());
    assertEquals("linux", contents.osType());
    assertEquals("abc-123", contents.guestIdentity());
    assertEquals(1, contents.excludedDisks());
    assertEquals(
        List.of(new BackupContents.Disk(0, 32768, false), new BackupContents.Disk(2, 8192, false)),
        contents.disks());
  }

  @Test
  void failuresHaveTheReasonFromTheLog() {
    pve.exits.put("vzdump", "job errors");
    pve.task("pve2", "vzdump", "105");
    pve.logs.put(
        pve.task("pve1", "vzdump", ""), List.of("ERROR: could not get storage information"));

    List<BackupFailure> failures = backups.failuresSince(Instant.EPOCH);

    assertEquals(2, failures.size());
    assertNull(failures.getFirst().vmid());
    assertEquals("job errors", failures.getFirst().reason());
    assertEquals(105, failures.getLast().vmid());
    assertEquals("no space left", failures.getLast().reason());
  }

  @Test
  void aManualBackupIsProtectedAndRemovesNothing() {
    pve.configs.put(105, new LinkedHashMap<>(Map.of("name", "web")));

    Backup made = backups.backUp(new BackupRequest(105, "nas", "web, backup 77", true));

    assertEquals("web, backup 77", made.notes());
    assertTrue(made.isProtected());
    assertEquals(2, pve.backups.size());
  }

  @Test
  void aTakenOverBackupIsNotStartedAgain() {
    pve.configs.put(105, new LinkedHashMap<>(Map.of("name", "web")));
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    BackupRequest request = new BackupRequest(105, "nas", "web, backup 77", true);
    saved.run(() -> backups.backUp(request));
    // The first worker died before it could save the task.
    SavedCheckpoint before = new SavedCheckpoint(saved.history.get(1));

    before.run(() -> assertEquals(105, pve.connect().backUp(request).vmid()));

    assertEquals(1, pve.count("POST /nodes/pve1/vzdump"));
  }

  @Test
  void aFailedBackupSaysWhy() {
    pve.configs.put(105, new LinkedHashMap<>(Map.of("name", "web")));
    pve.exits.put("vzdump", "job errors");

    var failure =
        assertThrows(
            ProxmoxApiException.class,
            () -> backups.backUp(new BackupRequest(105, "nas", "n", true)));

    assertTrue(failure.getMessage().contains("no space left"), failure.getMessage());
  }

  @Test
  void aProtectedBackupCanBeDeletedAndTwiceDoesNoHarm() {
    pve.backups.get(VOLUME).put("protected", 1);

    backups.delete(VOLUME);
    backups.delete(VOLUME);

    assertTrue(pve.backups.isEmpty());
  }

  // Restore

  private NewVmRestore restore(Set<Integer> held) {
    return new NewVmRestore(
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        "web old",
        "pve1",
        VOLUME,
        "local-lvm",
        List.of("virtio,bridge=vnet7,firewall=1"),
        held);
  }

  @Test
  void aNewVmHasOnlyTheNetworkCardsThatWereAskedFor() {
    RestoredVm vm = backups.restoreAsNew(restore(Set.of(100)));

    assertEquals(101, vm.vmid());
    Map<String, Object> config = pve.configs.get(101);
    assertEquals("web-old", config.get("name"));
    assertEquals("virtio,bridge=vnet7,firewall=1", config.get("net0"));
    assertFalse(config.containsKey("net1"));
    assertFalse(config.containsKey("hostpci0"), "devices belong to the VM that had them");
    assertFalse(config.containsKey("usb0"));
    assertEquals("none,media=cdrom", config.get("ide2"));
    assertTrue(config.get("description").toString().contains("0000-000000000001"));
    assertTrue(pve.rules.get(101).isEmpty(), "rules in the backup are for its own cards");
  }

  @Test
  void aTakenOverRestoreLeavesOneVm() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    saved.run(() -> backups.restoreAsNew(restore(Set.of())));
    int beforeTask = 2; // the number, then the time of the node
    SavedCheckpoint second = new SavedCheckpoint(saved.history.get(beforeTask));

    second.run(() -> assertEquals(100, pve.connect().restoreAsNew(restore(Set.of())).vmid()));

    assertEquals(1, pve.configs.size());
    assertEquals(1, pve.count("POST /nodes/pve1/qemu"));
  }

  @Test
  void aFailedRestoreLeavesNoVm() {
    pve.exits.put("qmrestore", "unable to restore");

    assertThrows(ProxmoxApiException.class, () -> backups.restoreAsNew(restore(Set.of())));

    assertTrue(pve.configs.isEmpty());
  }

  private void vmToReplace() {
    pve.configs.put(
        105,
        new LinkedHashMap<>(
            Map.of("name", "web-now", "description", "mine", "net0", "virtio=AA,bridge=vnet9")));
    pve.snapshots.put(
        105,
        new ArrayList<>(List.of(Map.of("name", "s1", "snaptime", 1), Map.of("name", "current"))));
    pve.rules.put(
        105,
        new ArrayList<>(
            List.of(FakeBackupCluster.rule("first", 0), FakeBackupCluster.rule("second", 1))));
  }

  @Test
  void aVmThatIsReplacedKeepsNameCardsAndRules() {
    vmToReplace();
    pve.configs.get(105).put("usb0", "mapping=dongle-b");
    pve.configs.get(105).put("usb2", "mapping=dongle-c");

    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    saved.run(() -> backups.restoreOver(105, VOLUME));

    Map<String, Object> config = pve.configs.get(105);
    assertEquals("mapping=dongle-b", config.get("usb0"));
    assertEquals("mapping=dongle-c", config.get("usb2"));
    assertFalse(config.containsKey("hostpci0"), "another VM can have the device of the backup");
    assertEquals("4096", config.get("memory"));
    assertEquals("web-now", config.get("name"));
    assertEquals("mine", config.get("description"));
    assertEquals("virtio=AA,bridge=vnet9", config.get("net0"));
    assertFalse(config.containsKey("net1"));
    assertEquals(
        List.of("first", "second"),
        pve.rules.get(105).stream().map(rule -> rule.get("comment")).toList());
    assertEquals(1, pve.snapshots.get(105).size());

    // A second worker that takes over after the task began ends with the same VM.
    pve.configs.get(105).put("net1", "virtio,bridge=vmbr1");
    new SavedCheckpoint(saved.state()).run(() -> pve.connect().restoreOver(105, VOLUME));
    assertFalse(pve.configs.get(105).containsKey("net1"));
    assertEquals(1, pve.requests.stream().filter("POST /nodes/pve1/qemu"::equals).count());
  }

  @Test
  void aDiskThatIsNewerThanTheBackupGoesWithTheRest() {
    vmToReplace();
    Map<String, Object> config = pve.configs.get(105);
    config.put("scsi5", "local-lvm:vm-105-disk-5,size=1G");
    config.put("scsi6", "local-lvm:vm-105-disk-6,backup=0,size=1G");
    config.put("unused0", "local-lvm:vm-105-disk-9");

    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    saved.run(() -> backups.restoreOver(105, VOLUME));

    // The one that is in no backup and the one that nobody used are not Muxon's to delete.
    assertEquals(List.of("local-lvm:vm-105-disk-6", "local-lvm:vm-105-disk-9"), unusedDisks());

    // A second worker that takes over knows from the checkpoint what was replaced.
    pve.configs.get(105).put("unused7", "local-lvm:vm-105-disk-5");
    new SavedCheckpoint(saved.state()).run(() -> pve.connect().restoreOver(105, VOLUME));
    assertEquals(List.of("local-lvm:vm-105-disk-6", "local-lvm:vm-105-disk-9"), unusedDisks());
  }

  private List<String> unusedDisks() {
    return pve.configs.get(105).entrySet().stream()
        .filter(entry -> entry.getKey().startsWith("unused"))
        .map(entry -> entry.getValue().toString())
        .sorted()
        .toList();
  }

  @Test
  void aRunningVmIsNotReplaced() {
    vmToReplace();
    pve.running = "105";

    var refused =
        assertThrows(RestoreNotStartedException.class, () -> backups.restoreOver(105, VOLUME));
    assertFalse(refused.snapshotsDeleted());
    assertEquals(0, pve.count("POST /nodes/pve1/qemu"));
    assertEquals(2, pve.snapshots.get(105).size());
  }

  @Test
  void aVmWhoseRestoreFailsStillHasItsCards() {
    vmToReplace();
    pve.exits.put("qmrestore", "unable to restore");

    assertThrows(
        ProxmoxApiException.class,
        () -> new SavedCheckpoint(Map.of()).run(() -> backups.restoreOver(105, VOLUME)));

    assertEquals("virtio=AA,bridge=vnet9", pve.configs.get(105).get("net0"));
  }

  @Test
  void aFailedRestoreDeletesNoDisk() {
    vmToReplace();
    pve.configs.get(105).put("scsi5", "local-lvm:vm-105-disk-5,size=1G");
    pve.exits.put("qmrestore", "unable to restore");

    assertThrows(
        ProxmoxApiException.class,
        () -> new SavedCheckpoint(Map.of()).run(() -> backups.restoreOver(105, VOLUME)));

    assertTrue(unusedDisks().contains("local-lvm:vm-105-disk-5"));
  }
}
