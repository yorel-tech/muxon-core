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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.proxmox.ProxmoxVmBuild.Built;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A creation that is repeated must end with one VM, and must never touch someone else's. */
class ProxmoxVmBuildTest {

  private static final String VM = "/api2/json/nodes/pve1/qemu/101";
  private static final String TASKS = "/api2/json/nodes/pve1/tasks";
  private static final Map<String, Object> REQUESTED =
      Map.of("createNode", "pve1", "createVmid", 101, "createTask", "");
  private static final Map<String, Object> STARTED =
      Map.of("createNode", "pve1", "createVmid", 101, "createTask", "UPID1");

  private final UUID vmId = UUID.randomUUID();
  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxVmBuild build =
      new ProxmoxVmBuild(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")),
          duration -> {});

  @AfterEach
  void stop() {
    pve.close();
  }

  @Test
  void savesTheNumberBeforeTheRequestAndTheTaskAfterIt() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    task("UPID1", "WARNINGS: 1");

    Built built =
        saved.during(
            () -> {
              try {
                return build.create(
                    pve.baseUrl(),
                    "pve1",
                    Set.of(),
                    () -> 101,
                    vmid -> {
                      assertEquals(REQUESTED, saved.state());
                      return "UPID1";
                    });
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });

    assertEquals(new Built("pve1", 101), built);
    assertEquals(STARTED, saved.history.get(2));
  }

  @Test
  void aFirstAttemptFindsNothing() {
    assertEquals(Optional.empty(), earlier(Map.of()));
    assertTrue(pve.requests().isEmpty());
  }

  @Test
  void waitsForTheTaskAndContinuesWithItsVm() {
    pve.enqueueGet(TASKS + "/UPID1/status", "{\"status\":\"running\"}");
    task("UPID1", "OK");
    exists("Web server\nmuxon-vm-id: " + vmId + "\n");

    assertEquals(Optional.of(new Built("pve1", 101)), earlier(STARTED));
  }

  @Test
  void findsTheTaskWhenTheWorkerDiedBeforeItCouldSaveIt() {
    pve.enqueueGet(
        TASKS, "[{\"upid\":\"UPID1\",\"starttime\":200},{\"upid\":\"OLD\",\"starttime\":100}]");
    task("UPID1", "OK");
    exists("muxon-vm-id: " + vmId);

    assertEquals(Optional.of(new Built("pve1", 101)), earlier(REQUESTED));
  }

  @Test
  void startsAgainWhenTheRequestNeverArrived() {
    pve.enqueueGet(TASKS, "[]");
    pve.enqueueGet("/api2/json/cluster/resources", "[]");

    assertEquals(Optional.empty(), earlier(REQUESTED));
  }

  @Test
  void deletesWhatAFailedCreationLeft() {
    task("UPID1", "storage is full");
    exists("muxon-vm-id: " + vmId);
    pve.enqueue("DELETE", VM, 200, "{\"data\":\"UPID2\"}");
    task("UPID2", "OK");

    assertEquals(Optional.empty(), earlier(STARTED));
    assertEquals(1, pve.countRequests("DELETE", VM));
  }

  @Test
  void leavesAVmAloneThatSomeoneElseGaveTheSameNumber() {
    for (String notes : new String[] {"", "muxon-vm-id: " + UUID.randomUUID()}) {
      task("UPID1", "storage is full");
      exists(notes);

      assertEquals(Optional.empty(), earlier(STARTED));
    }
    assertEquals(0, pve.countRequests("DELETE", VM));
  }

  @Test
  void doesNotGuessWhenProxmoxForgotTheTask() {
    pve.enqueue("GET", TASKS + "/UPID1/status", 500, "{\"message\":\"no such task\"}");
    exists("muxon-vm-id: " + vmId);

    ProxmoxApiException failure = assertThrows(ProxmoxApiException.class, () -> earlier(STARTED));

    assertTrue(failure.getMessage().contains("VM 101 on node pve1"), failure.getMessage());
    assertEquals(0, pve.countRequests("DELETE", VM));
  }

  @Test
  void savesThatADeletionBegan() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    pve.enqueue("DELETE", VM, 200, "{\"data\":\"UPID2\"}");
    task("UPID2", "OK");

    saved.run(
        () -> {
          assertFalse(ProxmoxVmBuild.deletionBegan());
          build.delete("pve1", 101);
          assertTrue(ProxmoxVmBuild.deletionBegan());
        });
  }

  private Optional<Built> earlier(Map<String, Object> state) {
    return new SavedCheckpoint(state).during(() -> build.earlier(vmId));
  }

  private void task(String upid, String exitStatus) {
    pve.enqueueGet(
        TASKS + "/" + upid + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"" + exitStatus + "\"}");
  }

  private void exists(String notes) {
    pve.enqueueGet(
        "/api2/json/cluster/resources", "[{\"type\":\"qemu\",\"node\":\"pve1\",\"vmid\":101}]");
    pve.enqueueGet(VM + "/config", "{\"description\":\"" + notes.replace("\n", "\\n") + "\"}");
  }
}
