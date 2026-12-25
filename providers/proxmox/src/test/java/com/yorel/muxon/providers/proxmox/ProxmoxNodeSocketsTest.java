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

import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxNodeSocketsTest {

  private static final String STATUS = "/api2/json/nodes/pve1/status";

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private OptionalInt read() {
    return ProxmoxNodeSockets.connect(server.baseUrl(), Map.of("apiToken", "t")).read("pve1");
  }

  @Test
  void readsTheSocketsFromTheStatusOfTheNode() {
    server.enqueueGet(STATUS, "{\"cpuinfo\":{\"cpus\":32,\"cores\":8,\"sockets\":2}}");
    assertEquals(OptionalInt.of(2), read());
  }

  @Test
  void aNodeThatDoesNotSayHasNoCount() {
    server.enqueueGet(STATUS, "{\"cpuinfo\":{\"cpus\":32}}");
    assertEquals(OptionalInt.empty(), read());
  }

  @Test
  void aNodeThatCannotBeReadHasNoCount() {
    server.enqueue("GET", STATUS, 403, "{}");
    assertEquals(OptionalInt.empty(), read());
  }
}
