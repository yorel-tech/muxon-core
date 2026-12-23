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

import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.VmCreationRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxFirstBootTest {

  private static final String AGENT = "/api2/json/nodes/pve/qemu/101/agent/";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxFirstBoot firstBoot =
      new ProxmoxFirstBoot(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")));

  @AfterEach
  void stop() {
    pve.close();
  }

  @Test
  void readsReachableAddressesAndTheCloudInitResult() {
    pve.enqueueGet(
        AGENT + "network-get-interfaces",
        "{\"result\":[{\"ip-addresses\":[{\"ip-address\":\"127.0.0.1\"}]},"
            + "{\"ip-addresses\":[{\"ip-address\":\"192.168.0.50\"},"
            + "{\"ip-address\":\"fe80::1\"}]}]}");
    pve.enqueueGet(AGENT + "get-host-name", "{\"result\":{\"host-name\":\"web-1\"}}");
    pve.enqueueGet(AGENT + "file-read", "{\"content\":\"{}\"}");

    GuestAgentInfo info = firstBoot.query("pve", 101);

    assertEquals(List.of("192.168.0.50"), info.ipAddresses());
    assertEquals("web-1", info.hostname());
    assertEquals("{}", info.cloudInitStatusJson());
  }

  @Test
  void anUnreachableAgentIsNotAnError() {
    GuestAgentInfo info = firstBoot.query("pve", 101);

    assertFalse(info.agentReachable());
    assertNull(info.hostname());
  }

  @Test
  void makesTheVmNameAcceptableToProxmox() {
    assertEquals("Web-server-1", ProxmoxVmProvider.proxmoxName(named("Web server_1!")));
    assertEquals("vm-12345678", ProxmoxVmProvider.proxmoxName(named("___")));
  }

  private static VmCreationRequest named(String name) {
    return VmCreationRequest.builder()
        .vmId(UUID.fromString("12345678-0000-0000-0000-000000000000"))
        .metadata(Map.of("name", name))
        .build();
  }
}
