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
package com.yorel.muxon.providers.libvirt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.libvirt.NodeInfo;

class LibvirtNodeInventorySupportTest {

  @Test
  void countsTheSocketsOfEveryNumaNode() {
    assertEquals(2, LibvirtNodeInventorySupport.sockets(info(2, 1)));
    assertEquals(1, LibvirtNodeInventorySupport.sockets(info(1, 1)));
  }

  @Test
  void aHostThatReportsNoNumaNodesStillHasItsSockets() {
    assertEquals(2, LibvirtNodeInventorySupport.sockets(info(0, 2)));
  }

  private static NodeInfo info(int numaNodes, int sockets) {
    NodeInfo info = new NodeInfo();
    info.nodes = numaNodes;
    info.sockets = sockets;
    return info;
  }
}
