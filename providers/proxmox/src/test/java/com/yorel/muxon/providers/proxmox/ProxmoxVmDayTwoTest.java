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

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.providers.VmTuning;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmDayTwoTest {

  private static final String VM = "/api2/json/nodes/pve2/qemu/101";
  private static final String UPID = "UPID1";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxVmDayTwo vms =
      new ProxmoxVmDayTwo(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")),
          duration -> {});

  @AfterEach
  void stop() {
    pve.close();
  }

  private void located() {
    pve.enqueueGet(
        "/api2/json/cluster/resources", "[{\"type\":\"qemu\",\"node\":\"pve2\",\"vmid\":101}]");
  }

  private void status(String status) {
    pve.enqueueGet(VM + "/status/current", "{\"status\":\"" + status + "\"}");
  }

  private void task(String method, String path, String exitStatus) {
    pve.enqueue(method, path, 200, "{\"data\":\"" + UPID + "\"}");
    pve.enqueueGet(
        "/api2/json/nodes/pve2/tasks/" + UPID + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"" + exitStatus + "\"}");
  }

  private static VmResizeRequest resize(Integer cpus, Integer memory, Map<Integer, Long> disks) {
    return new VmResizeRequest(UUID.randomUUID(), "101", cpus, memory, disks, "c");
  }

  private static VmSnapshotRequest snapshot(boolean memory) {
    return new VmSnapshotRequest(UUID.randomUUID(), "101", "mx1", "before", memory, "c");
  }

  @Test
  void resizesAStoppedVmAndGrowsItsDisks() {
    located();
    status("stopped");
    pve.enqueueGet(VM + "/config", "{\"memory\":\"2048\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/config", "{\"scsi3\":\"local-lvm:vm-101-disk-1,size=10G\"}");
    task("PUT", VM + "/resize", "OK");

    VmResizeResult result = vms.resize(101, resize(4, 8192, Map.of(3, 20480L)));

    assertTrue(result.succeeded(), result.errorMessage());
    assertEquals(4, result.cpus());
    assertEquals(Map.of(3, 20480L), result.diskSizesMb());
    String config = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(config.contains("cores=4") && config.contains("memory=8192"), config);
    String grown = pve.lastRequest("PUT", VM + "/resize").body();
    assertTrue(grown.contains("disk=scsi3") && grown.contains("size=20480M"), grown);
  }

  @Test
  void refusesToChangeCpusOfARunningVm() {
    located();
    status("running");

    VmResizeResult result = vms.resize(101, resize(4, null, Map.of()));

    assertFalse(result.succeeded());
    assertNull(result.cpus());
    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void reportsWhatWasAppliedWhenADiskFails() {
    located();
    status("stopped");
    pve.enqueueGet(VM + "/config", "{\"memory\":\"2048\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/config", "{\"scsi0\":\"local-lvm:vm-101-disk-0,size=10G\"}");
    task("PUT", VM + "/resize", "no space left");

    VmResizeResult result = vms.resize(101, resize(null, 4096, Map.of(0, 20480L)));

    assertFalse(result.succeeded());
    assertEquals(4096, result.memoryMb());
    assertEquals(Map.of(), result.diskSizesMb());
    assertTrue(result.errorMessage().contains("no space left"), result.errorMessage());
  }

  @Test
  void takesASnapshotWithMemory() {
    located();
    pve.enqueueGet(VM + "/snapshot", "[{\"name\":\"current\"}]");
    task("POST", VM + "/snapshot", "OK");

    vms.createSnapshot(101, snapshot(true));

    String body = pve.lastRequest("POST", VM + "/snapshot").body();
    assertTrue(body.contains("snapname=mx1") && body.contains("vmstate=1"), body);
  }

  @Test
  void repeatedSnapshotAndDeleteOfAMissingOneDoNothing() {
    located();
    pve.enqueueGet(VM + "/snapshot", "[{\"name\":\"mx1\"}]");
    vms.createSnapshot(101, snapshot(false));

    located();
    pve.enqueueGet(VM + "/snapshot", "[]");
    vms.deleteSnapshot(101, snapshot(false));

    assertEquals(0, pve.countRequests("POST", VM + "/snapshot"));
    assertEquals(0, pve.countRequests("DELETE", VM + "/snapshot/mx1"));
  }

  @Test
  void deletesASnapshot() {
    located();
    pve.enqueueGet(VM + "/snapshot", "[{\"name\":\"mx1\"}]");
    task("DELETE", VM + "/snapshot/mx1", "OK");

    vms.deleteSnapshot(101, snapshot(false));

    assertEquals(1, pve.countRequests("DELETE", VM + "/snapshot/mx1"));
  }

  @Test
  void revertReportsWhetherTheVmRuns() {
    located();
    config("{\"usb1\":\"mapping=dongle-a\"}");
    task("POST", VM + "/snapshot/mx1/rollback", "WARNINGS: 1");
    config("{\"usb1\":\"mapping=dongle-a\"}");
    status("stopped");

    assertEquals(VmPowerState.OFF, vms.revertSnapshot(101, snapshot(false)).powerState());
    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void aRevertLeavesTheDevicesThatTheVmHasNow() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    located();
    config("{\"usb1\":\"mapping=dongle-b\",\"hostpci0\":\"mapping=l40s\"}");
    task("POST", VM + "/snapshot/mx1/rollback", "OK");
    config("{\"usb0\":\"mapping=dongle-a\",\"hostpci0\":\"mapping=l40s\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    status("stopped");

    saved.run(() -> vms.revertSnapshot(101, snapshot(false)));

    String change = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(change.contains("usb1=mapping%3Ddongle-b"), change);
    assertTrue(change.contains("delete=usb0"), change);
    assertFalse(change.contains("hostpci0"), change);
  }

  private void config(String json) {
    pve.enqueueGet(VM + "/config", json);
  }

  @Test
  void failedRollbackSaysWhy() {
    located();
    config("{}");
    task("POST", VM + "/snapshot/mx1/rollback", "can't rollback, not most recent snapshot");

    ProxmoxApiException thrown =
        assertThrows(ProxmoxApiException.class, () -> vms.revertSnapshot(101, snapshot(false)));

    assertTrue(thrown.getMessage().contains("not most recent snapshot"));
  }

  @Test
  void aRepeatedRevertDoesNotRollBackAgain() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    located();
    config("{}");
    task("POST", VM + "/snapshot/mx1/rollback", "OK");
    saved.run(
        () ->
            // The worker dies before it reads the state of the VM.
            assertThrows(
                ProxmoxApiException.class, () -> vms.revertSnapshot(101, snapshot(false))));

    for (int i = 0; i < 2; i++) {
      pve.enqueueGet(
          "/api2/json/nodes/pve2/tasks/" + UPID + "/status",
          "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");
    }
    located();
    config("{}");
    status("running");
    saved.run(
        () -> assertEquals(VmPowerState.ON, vms.revertSnapshot(101, snapshot(false)).powerState()));

    assertEquals(1, pve.countRequests("POST", VM + "/snapshot/mx1/rollback"));
  }

  @Test
  void aRepeatedSnapshotWaitsForTheOneThatIsBeingTaken() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of("taskNode", "pve2", "task", UPID));
    pve.enqueueGet("/api2/json/nodes/pve2/tasks/" + UPID + "/status", "{\"status\":\"running\"}");
    pve.enqueueGet(
        "/api2/json/nodes/pve2/tasks/" + UPID + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");
    located();
    pve.enqueueGet(VM + "/snapshot", "[{\"name\":\"mx1\"}]");

    saved.run(() -> vms.createSnapshot(101, snapshot(false)));

    assertEquals(2, pve.countRequests("GET", "/api2/json/nodes/pve2/tasks/" + UPID + "/status"));
    assertEquals(0, pve.countRequests("POST", VM + "/snapshot"));
  }

  @Test
  void lessMemoryLowersTheMinimumToo() {
    located();
    status("stopped");
    pve.enqueueGet(VM + "/config", "{\"memory\":\"8192\",\"balloon\":4096}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    assertTrue(vms.resize(101, resize(null, 2048, Map.of())).succeeded());

    String config = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(config.contains("memory=2048") && config.contains("balloon=2048"), config);
  }

  private Map<String, String> sent() {
    return java.util.Arrays.stream(pve.lastRequest("PUT", VM + "/config").body().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            java.util.stream.Collectors.toMap(
                pair -> pair[0],
                pair ->
                    java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8)));
  }

  @Test
  void theMarkKeepsTheTagsAndNotesOfOthers() {
    located();
    pve.enqueueGet(
        VM + "/config",
        "{\"digest\":\"d1\",\"tags\":\"prod;web\",\"description\":\"Ask Ann\\nmuxon-vm=1\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    vms.mark(101);

    assertEquals(
        Map.of(
            "digest", "d1",
            "tags", "prod;web;muxon",
            "description", ProxmoxVmDayTwo.MANAGED_NOTE + "\n\nAsk Ann\nmuxon-vm=1"),
        sent());
  }

  @Test
  void aVmThatIsMarkedIsLeftAlone() {
    located();
    pve.enqueueGet(
        VM + "/config",
        "{\"tags\":\"muxon\",\"description\":\"" + ProxmoxVmDayTwo.MANAGED_NOTE + "\"}");

    vms.mark(101);

    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void theNoteIsWrittenWhenTheTagIsRefused() {
    located();
    pve.enqueueGet(VM + "/config", "{}");
    pve.enqueue("PUT", VM + "/config", 403, "{\"data\":null}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    vms.mark(101);

    assertEquals(Map.of("description", ProxmoxVmDayTwo.MANAGED_NOTE), sent());
  }

  @Test
  void tellsProxmoxWhatIsGuaranteed() {
    located();
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    vms.tune(101, new VmTuning(404, 2048L));
    String config = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(config.contains("cpuunits=404") && config.contains("balloon=2048"), config);
    assertFalse(config.contains("delete"), config);

    located();
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    vms.tune(101, VmTuning.DEFAULT);
    assertTrue(
        pve.lastRequest("PUT", VM + "/config").body().matches("delete=cpuunits(,|%2C)balloon"));
  }
}
