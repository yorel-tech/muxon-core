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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxDiskResizerTest {

  private static final String VM = "/api2/json/nodes/pve/qemu/101";
  private static final String TASK = "/api2/json/nodes/pve/tasks/UPID1/status";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxDiskResizer resizer =
      new ProxmoxDiskResizer(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")));

  @AfterEach
  void stop() {
    pve.close();
  }

  @Test
  void growsADiskSmallerThanRequested() {
    pve.enqueueGet(VM + "/config", "{\"scsi0\":\"local-lvm:vm-101-disk-0,size=3584M\"}");
    pve.enqueue("PUT", VM + "/resize", 200, "{\"data\":\"UPID1\"}");
    pve.enqueueGet(TASK, "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");

    resizer.growTo("pve", 101, "scsi0", 51200);

    String body = pve.lastRequest("PUT", VM + "/resize").body();
    assertTrue(body.contains("disk=scsi0") && body.contains("size=51200M"), body);
    assertEquals(1, pve.countRequests("GET", TASK));
  }

  @Test
  void keepsADiskThatIsAlreadyLargeEnough() {
    pve.enqueueGet(VM + "/config", "{\"scsi0\":\"local-lvm:vm-101-disk-0,size=50G\"}");

    resizer.growTo("pve", 101, "scsi0", 20480);

    assertEquals(0, pve.countRequests("PUT", VM + "/resize"));
  }

  @Test
  void reportsAFailedResize() {
    pve.enqueueGet(VM + "/config", "{\"scsi0\":\"local-lvm:vm-101-disk-0,size=1G\"}");
    pve.enqueue("PUT", VM + "/resize", 200, "{\"data\":\"UPID1\"}");
    pve.enqueueGet(TASK, "{\"status\":\"stopped\",\"exitstatus\":\"no space left\"}");

    assertThrows(ProxmoxApiException.class, () -> resizer.growTo("pve", 101, "scsi0", 2048));
  }

  @Test
  void readsEverySizeUnit() {
    assertEquals(0, ProxmoxDiskResizer.sizeMb("a:b,size=528K").compareTo(sizeOf("0.515625")));
    assertEquals(0, ProxmoxDiskResizer.sizeMb("a:b,size=3.5G,ssd=1").compareTo(sizeOf("3584")));
    assertEquals(0, ProxmoxDiskResizer.sizeMb("size=1T").compareTo(sizeOf("1048576")));
    assertThrows(IllegalStateException.class, () -> ProxmoxDiskResizer.sizeMb("a:b"));
  }

  private static BigDecimal sizeOf(String mb) {
    return new BigDecimal(mb);
  }
}
