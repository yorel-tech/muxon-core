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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveNode;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmMoveResult.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmMovesTest {

  private static final String VM = "/api2/json/nodes/pve1/qemu/101";
  private static final String TASK = "/api2/json/nodes/pve1/tasks/UPID1";
  private static final VmMoveNode PVE1 = new VmMoveNode(UUID.randomUUID(), "pve1");
  private static final VmMoveNode PVE2 = new VmMoveNode(UUID.randomUUID(), "pve2");
  private static final VmMoveNode PVE3 = new VmMoveNode(UUID.randomUUID(), "pve3");
  private static final String SHARED = "{\"scsi0\":\"ceph:vm-101-disk-0,size=10G\"}";
  private static final String LOCAL = "{\"scsi0\":\"local-lvm:vm-101-disk-0,size=10G\"}";
  private static final String LOCAL_DISK =
      "\"local_disks\":[{\"volid\":\"local-lvm:vm-101-disk-0\",\"size\":10737418240}]";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxVmMoves moves =
      new ProxmoxVmMoves(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")),
          duration -> {});
  private final List<Integer> progress = new ArrayList<>();

  @AfterEach
  void stop() {
    pve.close();
  }

  private void on(String node) {
    pve.enqueueGet(
        "/api2/json/cluster/resources",
        "[{\"type\":\"qemu\",\"node\":\"" + node + "\",\"vmid\":101}]");
  }

  private VmMoveCheck check(String status, String config, String answer, String snapshots) {
    on("pve1");
    pve.enqueueGet(VM + "/status/current", "{\"status\":\"" + status + "\"}");
    pve.enqueueGet(VM + "/config", config);
    pve.enqueueGet(VM + "/migrate", "{" + answer + "}");
    pve.enqueueGet(
        "/api2/json/storage",
        "[{\"storage\":\"ceph\",\"type\":\"rbd\",\"shared\":1},"
            + "{\"storage\":\"local\",\"type\":\"dir\"},"
            + "{\"storage\":\"local-lvm\",\"type\":\"lvmthin\",\"nodes\":\"pve1,pve2\"},"
            + "{\"storage\":\"tank\",\"type\":\"zfspool\"}]");
    pve.enqueueGet(VM + "/snapshot", snapshots);
    return moves.check(101, List.of(PVE2, PVE3));
  }

  private static final String NO_SNAPSHOT = "[{\"name\":\"current\"}]";
  private static final String SNAPSHOT = "[{\"name\":\"before\"},{\"name\":\"current\"}]";

  @Test
  void aVmOnSharedStorageCanGoAnywhere() {
    VmMoveCheck check = check("running", SHARED, "\"local_disks\":[]", SNAPSHOT);

    assertTrue(check.running());
    assertEquals(List.of(), check.obstacles());
    assertEquals(Map.of(), check.obstaclesByNode());
    assertEquals(0, check.localDiskBytes());
  }

  @Test
  void localDisksAreCountedAndNeedTheirStorageOnTheTarget() {
    VmMoveCheck check = check("running", LOCAL, LOCAL_DISK, NO_SNAPSHOT);

    assertEquals(List.of(), check.obstacles());
    assertEquals(10737418240L, check.localDiskBytes());
    assertEquals(Map.of(PVE3.id(), List.of("no storage local-lvm")), check.obstaclesByNode());
  }

  @Test
  void snapshotsOnStorageThatCannotSendThemBlockEveryMove() {
    VmMoveCheck check = check("stopped", LOCAL, LOCAL_DISK, SNAPSHOT);

    assertFalse(check.running());
    assertTrue(check.obstacles().getFirst().contains("Delete the snapshots first"));
    assertEquals(check.obstacles(), check.obstaclesWhenStopped());
  }

  @Test
  void snapshotsOnZfsOnlyBlockWhileTheVmRuns() {
    VmMoveCheck check =
        check(
            "running",
            "{\"scsi0\":\"tank:vm-101-disk-0\"}",
            "\"local_disks\":[{\"volid\":\"tank:vm-101-disk-0\",\"size\":5}]",
            SNAPSHOT);

    assertTrue(check.obstacles().getFirst().contains("or stop the VM"));
    assertEquals(List.of(), check.obstaclesWhenStopped());
  }

  @Test
  void localIsosAndTheFirstBootDiskMustBeDetached() {
    VmMoveCheck check =
        check(
            "stopped",
            "{\"scsi0\":\"ceph:vm-101-disk-0\",\"ide2\":\"local:iso/muxon-seed-1.iso,media=cdrom\","
                + "\"ide0\":\"local:iso/debian.iso,media=cdrom\",\"sata1\":\"none,media=cdrom\"}",
            "\"local_disks\":[{\"volid\":\"local:iso/muxon-seed-1.iso\"},"
                + "{\"volid\":\"local:iso/debian.iso\",\"cdrom\":1}]",
            NO_SNAPSHOT);

    assertEquals(2, check.obstacles().size());
    assertTrue(check.obstacles().get(0).startsWith("The first-boot disk is attached"));
    assertTrue(check.obstacles().get(1).contains("\"local\""));
    assertEquals(0, check.localDiskBytes());
  }

  @Test
  void mappedDevicesBlockWhileRunningAndOtherHardwareAlways() {
    VmMoveCheck mapped =
        check(
            "running",
            SHARED,
            "\"local_resources\":[\"hostpci0\"],\"mapped-resources\":[\"hostpci0\"]",
            NO_SNAPSHOT);
    assertEquals(1, mapped.obstacles().size());
    assertEquals(List.of(), mapped.obstaclesWhenStopped());

    VmMoveCheck plain = check("stopped", SHARED, "\"local_resources\":[\"usb0\"]", NO_SNAPSHOT);
    assertTrue(plain.obstacles().getFirst().contains("usb0"));
  }

  @Test
  void aVmUnderHaOrWithALockIsNotMoved() {
    on("pve1");
    pve.enqueueGet(VM + "/status/current", "{\"status\":\"running\",\"ha\":{\"managed\":1}}");
    pve.enqueueGet(VM + "/config", "{\"lock\":\"backup\"}");
    pve.enqueueGet(VM + "/migrate", "{}");
    pve.enqueueGet("/api2/json/storage", "[]");

    VmMoveCheck check = moves.check(101, List.of(PVE2));

    assertTrue(check.obstacles().get(0).contains("HA manager"));
    assertTrue(check.obstacles().get(1).contains("(backup)"));
  }

  @Test
  void passesOnWhyProxmoxRulesOutANode() {
    VmMoveCheck check =
        check(
            "stopped",
            SHARED,
            "\"not_allowed_nodes\":{\"pve2\":{\"unavailable_storages\":[\"ceph\"],"
                + "\"unavailable-resources\":[\"gpu\"]}}",
            NO_SNAPSHOT);

    assertEquals(
        Map.of(PVE2.id(), List.of("no storage ceph", "no hardware mapped as gpu")),
        check.obstaclesByNode());
  }

  // Move

  private void started(String status, String answer) {
    on("pve1");
    pve.enqueueGet(VM + "/status/current", "{\"status\":\"" + status + "\"}");
    pve.enqueueGet(VM + "/migrate", "{" + answer + "}");
    pve.enqueueGet("/api2/json/nodes/pve1/time", "{\"time\":1000}");
    pve.enqueue("POST", VM + "/migrate", 200, "{\"data\":\"UPID1\"}");
  }

  private void task(String status) {
    pve.enqueueGet(TASK + "/status", status);
  }

  private static final String RUNS = "{\"status\":\"running\"}";

  private static String ended(String exit) {
    return "{\"status\":\"stopped\",\"exitstatus\":\"" + exit + "\"}";
  }

  private VmMoveResult move(Duration timeout, IntPredicate cancelledAtPoll) {
    return moves.move(
        101,
        new VmMoveRequest(
            UUID.randomUUID(),
            "101",
            PVE1.id(),
            PVE2.id(),
            List.of(PVE1, PVE2, PVE3),
            List.of(),
            false,
            timeout,
            new VmMoveRequest.Watcher() {
              private int polls;

              @Override
              public void progress(int percent) {
                progress.add(percent);
              }

              @Override
              public boolean isCancelled() {
                return cancelledAtPoll.test(polls++);
              }
            }));
  }

  private String sent() {
    return pve.lastRequest("POST", VM + "/migrate").body();
  }

  @Test
  void movesARunningVmWithItsLocalDisksAndReportsProgress() {
    started("running", LOCAL_DISK + ",\"has-dbus-vmstate\":1");
    task(RUNS);
    pve.enqueueGet(
        TASK + "/log",
        "[{\"n\":1,\"t\":\"mirror-scsi0: transferred 512.0 MiB of 2.0 GiB (25.00%) in 1s\"}]");
    task(ended("OK"));
    on("pve2");

    VmMoveResult result = move(Duration.ofHours(1), poll -> false);

    assertEquals(VmMoveResult.moved(PVE2.id()), result);
    assertEquals(List.of(25), progress);
    assertTrue(sent().contains("target=pve2") && sent().contains("online=1"), sent());
    assertTrue(sent().contains("with-local-disks=1"), sent());
    assertTrue(sent().contains("with-conntrack-state=1"), sent());
    assertFalse(sent().contains("targetstorage") || sent().contains("force"), sent());
  }

  @Test
  void movesAStoppedVmOnSharedStorageOffline() {
    started("stopped", "\"local_disks\":[]");
    task(ended("OK"));
    on("pve2");

    assertEquals(Outcome.MOVED, move(Duration.ofHours(1), poll -> false).outcome());
    assertEquals("target=pve2", sent());
  }

  @Test
  void aFailedMoveSaysWhyAndWhereTheVmIs() {
    started("running", "");
    task(ended("migration aborted"));
    on("pve1");
    pve.enqueueGet(
        TASK + "/log",
        "[{\"t\":\"2027-01-01 10:00:00 ERROR: online migrate failure - no route to host\"},"
            + "{\"t\":\"2027-01-01 10:00:01 ERROR: migration aborted (duration 00:00:09)\"}]");

    assertEquals(
        VmMoveResult.failed(PVE1.id(), "online migrate failure - no route to host"),
        move(Duration.ofHours(1), poll -> false));
  }

  @Test
  void cancelStopsTheTaskAndWaitsForItsEnd() {
    started("running", "");
    task(RUNS);
    pve.enqueue("DELETE", TASK, 200, "{\"data\":null}");
    pve.enqueueGet(TASK + "/log", "[]");
    task(RUNS);
    pve.enqueueGet(TASK + "/log", "[]");
    task(ended("migration aborted"));
    on("pve1");

    assertEquals(VmMoveResult.cancelled(PVE1.id()), move(Duration.ofHours(1), poll -> true));
    assertEquals(1, pve.countRequests("DELETE", TASK));
  }

  @Test
  void aMoveThatWasDoneBeforeTheCancelCountsAsMoved() {
    started("running", "");
    task(RUNS);
    pve.enqueue("DELETE", TASK, 200, "{\"data\":null}");
    pve.enqueueGet(TASK + "/log", "[]");
    task(ended("OK"));
    on("pve2");

    assertEquals(Outcome.MOVED, move(Duration.ofHours(1), poll -> true).outcome());
  }

  @Test
  void aMoveThatTakesTooLongIsStopped() {
    started("running", "");
    task(RUNS);
    pve.enqueue("DELETE", TASK, 200, "{\"data\":null}");
    pve.enqueueGet(TASK + "/log", "[]");
    task(ended("migration aborted"));
    on("pve1");

    VmMoveResult result = move(Duration.ofNanos(1), poll -> false);

    assertEquals(Outcome.FAILED, result.outcome());
    assertTrue(result.error().contains("took longer"), result.error());
  }

  @Test
  void theNextWorkerWaitsForTheSameTask() {
    on("pve2");
    task(ended("OK"));
    on("pve2");
    SavedCheckpoint checkpoint =
        new SavedCheckpoint(Map.of("move", Map.of("node", "pve1", "since", 1000, "task", "UPID1")));

    checkpoint.run(
        () -> assertEquals(Outcome.MOVED, move(Duration.ofHours(1), poll -> false).outcome()));
    assertEquals(0, pve.countRequests("POST", VM + "/migrate"));
  }

  @Test
  void nothingIsDoneForAVmThatIsThereAlready() {
    on("pve2");

    assertEquals(Outcome.MOVED, move(Duration.ofHours(1), poll -> false).outcome());
    assertEquals(0, pve.countRequests("POST", VM + "/migrate"));
  }
}
