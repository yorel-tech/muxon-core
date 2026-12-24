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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxLibraryCopiesTest {

  private static final UUID LIBRARY = UUID.fromString("db3e7de4-0000-0000-0000-000000000001");
  private static final UUID ITEM = UUID.fromString("794a4bf0-0000-0000-0000-000000000002");
  private static final String COPY = "local:iso/muxon-db3e7de4-794a4bf0-proxmox-ve.iso";
  private static final String LOCAL =
      "{\"storage\":\"local\",\"content\":\"iso,vztmpl,backup,import\",\"active\":1,\"shared\":0}";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxLibraryCopies copies =
      new ProxmoxLibraryCopies(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")));

  @AfterEach
  void tearDown() {
    pve.close();
  }

  @Test
  void deletesTheCopyOnEveryNodeAndNothingElse() {
    nodes("pve1", "pve2");
    for (String node : List.of("pve1", "pve2")) {
      storages(node, LOCAL + ",{\"storage\":\"local-lvm\",\"content\":\"images\",\"active\":1}");
      volumes(
          node,
          "local",
          volume(COPY, "iso"),
          volume("local:iso/muxon-db3e7de4-11111111-other-item.iso", "iso"),
          volume("local:iso/muxon-seed-" + ITEM + ".iso", "iso"),
          volume("local:iso/debian.iso", "iso"),
          volume("local:backup/muxon-db3e7de4-794a4bf0-x.vma", "backup"));
      pve.enqueue("DELETE", deletePath(node, "local", COPY), 200, "{\"data\":null}");
    }

    ProxmoxLibraryCopies.Result result = copies.delete(LIBRARY, List.of(ITEM));

    assertEquals(new ProxmoxLibraryCopies.Result(2, List.of(), List.of()), result);
    assertEquals(2, deleteRequests());
  }

  @Test
  void deletesEveryDiskOfATemplate() {
    nodes("pve1");
    storages("pve1", LOCAL);
    String disk0 = "local:import/muxon-db3e7de4-794a4bf0-disk-0.qcow2";
    String disk1 = "local:import/muxon-db3e7de4-794a4bf0-disk-1.qcow2";
    volumes("pve1", "local", volume(disk0, "import"), volume(disk1, "import"));
    pve.enqueue("DELETE", deletePath("pve1", "local", disk0), 200, "{\"data\":null}");
    pve.enqueue("DELETE", deletePath("pve1", "local", disk1), 200, "{\"data\":null}");

    assertEquals(2, copies.delete(LIBRARY, List.of(ITEM)).deleted());
  }

  @Test
  void searchesSharedStorageOnce() {
    nodes("pve1", "pve2");
    String nfs = "{\"storage\":\"nfs\",\"content\":\"iso\",\"active\":1,\"shared\":1}";
    storages("pve1", nfs);
    storages("pve2", nfs);
    volumes("pve1", "nfs");

    assertEquals(List.of(), copies.delete(LIBRARY, List.of(ITEM)).problems());
    assertEquals(0, pve.countRequests("GET", "/api2/json/nodes/pve2/storage/nfs/content"));
  }

  @Test
  void aFailureOnOneNodeIsReportedAndTheOthersAreStillCleaned() {
    pve.enqueueGet(
        "/api2/json/nodes",
        "[{\"node\":\"pve1\",\"status\":\"online\"},{\"node\":\"pve2\",\"status\":\"offline\"},"
            + "{\"node\":\"pve3\",\"status\":\"online\"}]");
    storages("pve1", LOCAL);
    volumes("pve1", "local", volume(COPY, "iso"));
    pve.enqueue("DELETE", deletePath("pve1", "local", COPY), 403, "{\"data\":null}");
    storages("pve3", LOCAL);
    volumes("pve3", "local", volume(COPY, "iso"));
    pve.enqueue("DELETE", deletePath("pve3", "local", COPY), 200, "{\"data\":null}");

    ProxmoxLibraryCopies.Result result = copies.delete(LIBRARY, List.of(ITEM));

    assertEquals(1, result.deleted());
    assertEquals(2, result.problems().size());
    assertTrue(result.problems().get(0).startsWith(COPY + " on node pve1"));
    assertEquals("node pve2 is not online", result.problems().get(1));
  }

  @Test
  void aDeleteTaskThatFailsIsReported() {
    nodes("pve1");
    storages("pve1", LOCAL);
    volumes("pve1", "local", volume(COPY, "iso"));
    String upid = "UPID:pve1:1:2:3:imgdel::root@pam:";
    pve.enqueue("DELETE", deletePath("pve1", "local", COPY), 200, "{\"data\":\"" + upid + "\"}");
    pve.enqueueGet(
        "/api2/json/nodes/pve1/tasks/" + ProxmoxApiClient.encodeSegment(upid) + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"unlink failed\"}");

    ProxmoxLibraryCopies.Result result = copies.delete(LIBRARY, List.of(ITEM));

    assertEquals(0, result.deleted());
    assertEquals(1, result.problems().size());
  }

  @Test
  void storageThatIsNotActiveIsNamedAndSkipped() {
    nodes("pve1");
    storages("pve1", "{\"storage\":\"nfs\",\"content\":\"iso\",\"active\":0,\"shared\":1}");

    assertEquals(
        new ProxmoxLibraryCopies.Result(0, List.of("pve1/nfs"), List.of()),
        copies.delete(LIBRARY, List.of(ITEM)));
  }

  private long deleteRequests() {
    return pve.requests().stream().filter(request -> request.method().equals("DELETE")).count();
  }

  private void nodes(String... names) {
    pve.enqueueGet(
        "/api2/json/nodes",
        "["
            + String.join(
                ",",
                List.of(names).stream()
                    .map(name -> "{\"node\":\"" + name + "\",\"status\":\"online\"}")
                    .toList())
            + "]");
  }

  private void storages(String node, String json) {
    pve.enqueueGet("/api2/json/nodes/" + node + "/storage", "[" + json + "]");
  }

  private void volumes(String node, String storage, String... json) {
    pve.enqueueGet(
        "/api2/json/nodes/" + node + "/storage/" + storage + "/content",
        "[" + String.join(",", json) + "]");
  }

  private static String volume(String volumeId, String content) {
    return "{\"volid\":\"" + volumeId + "\",\"content\":\"" + content + "\"}";
  }

  private static String deletePath(String node, String storage, String volumeId) {
    return "/api2/json/nodes/"
        + node
        + "/storage/"
        + storage
        + "/content/"
        + ProxmoxApiClient.encodeSegment(volumeId);
  }
}
