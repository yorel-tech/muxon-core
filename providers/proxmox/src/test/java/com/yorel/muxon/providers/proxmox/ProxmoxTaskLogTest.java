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

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxTaskLogTest {

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxTaskLog log =
      ProxmoxTaskLog.connect(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret"));
  private final Instant since = Instant.ofEpochSecond(1000);

  @AfterEach
  void stop() {
    pve.close();
  }

  private void tasks(String json) {
    pve.enqueueGet("/api2/json/nodes/pve1/tasks", json);
  }

  @Test
  void namesWhoMadeTheLastMoveThatWorked() {
    tasks(
        """
        [{"user":"bob@pve","status":"migration aborted","endtime":1300},
         {"user":"ann@pam","status":"OK","endtime":1200},
         {"user":"eve@pam","status":"OK","endtime":1100}]
        """);
    assertEquals(Optional.of("ann@pam"), log.userOfLastMove("pve1", "101", since));
  }

  @Test
  void anOldMoveIsAnotherOne() {
    tasks("[{\"user\":\"ann@pam\",\"status\":\"OK\",\"endtime\":999}]");
    assertEquals(Optional.empty(), log.userOfLastMove("pve1", "101", since));
    assertEquals(Optional.empty(), log.userOfLastMove(null, "101", since));
  }
}
