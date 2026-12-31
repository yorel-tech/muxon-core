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

import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeUsage;
import com.yorel.muxon.providers.usage.StorageUsage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxUsageReaderTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  @Test
  void readsNodesAndTheirStorage() {
    server.enqueueGet(
        "/api2/json/cluster/resources",
        """
        [{"type":"node","node":"pve1","status":"online","cpu":0.25,"maxcpu":16,
          "mem":4096,"maxmem":8192},
         {"type":"node","node":"pve2","status":"offline","maxcpu":16},
         {"type":"storage","node":"pve1","storage":"local","shared":0,"disk":10,"maxdisk":100},
         {"type":"storage","node":"pve1","storage":"ceph","shared":1,"disk":30,"maxdisk":300},
         {"type":"storage","node":"pve1","storage":"unavailable"},
         {"type":"qemu","node":"pve1","vmid":100,"maxcpu":4,"maxdisk":50}]
        """);

    Map<String, NodeUsage> usage =
        ProxmoxUsageReader.connect(server.baseUrl(), Map.of("apiToken", "t")).read();

    assertEquals(2, usage.size());
    NodeUsage pve1 = usage.get("pve1");
    assertTrue(pve1.online());
    assertEquals(16, pve1.cpuTotal());
    assertEquals(4.0, pve1.cpuUsed(), 0.001);
    assertEquals(8192, pve1.memoryTotalBytes());
    assertEquals(4096, pve1.memoryUsedBytes());
    assertEquals(
        List.of(
            new StorageUsage("pve1/local", false, 100, 10),
            new StorageUsage("ceph", true, 300, 30)),
        pve1.storage());
    assertFalse(usage.get("pve2").online());
  }

  @Test
  void defaultsTheRealmOnlyWhenNoneIsGiven() {
    assertEquals("pam", ProxmoxUsageReader.withRealm(Map.of("username", "root")).get("realm"));
    assertEquals(
        "pve",
        ProxmoxUsageReader.withRealm(Map.of("username", "ops", "realm", "pve")).get("realm"));
    assertFalse(
        ProxmoxUsageReader.withRealm(Map.of("username", "root@pam", "realm", "pam"))
            .containsKey("realm"));
  }

  @Test
  void readsTheGuestsAndEveryStorageOfANode() {
    server.enqueueGet(
        "/api2/json/cluster/resources",
        """
        [{"type":"node","node":"pve1","status":"online","maxcpu":16},
         {"type":"storage","node":"pve1","storage":"local"},
         {"type":"storage","node":"pve1","storage":"pbs"},
         {"type":"qemu","node":"pve1","vmid":100,"name":"web","maxcpu":4,"maxmem":8589934592,
          "status":"stopped"},
         {"type":"qemu","node":"pve1","vmid":900,"name":"golden","template":1,"maxcpu":4},
         {"type":"lxc","node":"pve1","vmid":101,"name":"dns","maxcpu":1,"maxmem":536870912}]
        """);

    NodeUsage pve1 =
        ProxmoxUsageReader.connect(server.baseUrl(), Map.of("apiToken", "t")).read().get("pve1");

    assertEquals(List.of("local", "pbs"), pve1.storageNames());
    assertEquals(
        List.of(new Guest("100", "web", 4, 8192, null), new Guest("101", "dns", 1, 512, List.of())),
        pve1.guests());
  }
}
