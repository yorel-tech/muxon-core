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

import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Plan;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Request;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Live QEMU config: capacity fails before PUT, and a second attach does not add a NIC. */
class ProxmoxEdgeNicAttacherTest {

  @Test
  void capacityIsRejectedBeforeConfigIsWritten() throws Exception {
    try (MockPveServer server = new MockPveServer()) {
      String path = "/api2/json/nodes/pve1/qemu/100/config";
      server.enqueueGet(
          path,
          "{\"net0\":\"virtio,bridge=vmbr0\",\"net1\":\"virtio,bridge=vmbr1\","
              + "\"net2\":\"virtio,bridge=mxfirst,firewall=1\"}");
      ProxmoxEdgeNicAttacher attacher = new ProxmoxEdgeNicAttacher();
      IllegalStateException error =
          assertThrows(
              IllegalStateException.class,
              () ->
                  attacher.attach(
                      client(server),
                      "pve1",
                      "100",
                      new Request("SDN_VNET", "vmbr1", null, "mxsecond", null, 3, 8)));
      assertTrue(error.getMessage().contains("capacity"));
      assertEquals(0, server.countRequests("PUT", path));
    }
  }

  @Test
  void retryDoesNotDuplicateAnExistingVnetNic() throws Exception {
    try (MockPveServer server = new MockPveServer()) {
      String path = "/api2/json/nodes/pve1/qemu/100/config";
      server.enqueueGet(
          path,
          "{\"net0\":\"virtio,bridge=vmbr0\",\"net2\":\"virtio,bridge=mx4f7k2q,firewall=1\"}");
      Plan plan =
          new ProxmoxEdgeNicAttacher()
              .attach(
                  client(server),
                  "pve1",
                  "100",
                  new Request("SDN_VNET", "vmbr1", null, "mx4f7k2q", null, 8, 8));
      assertEquals("NOOP", plan.action());
      assertEquals(0, server.countRequests("PUT", path));
    }
  }

  @Test
  void firstAttachWritesTheNextFreeNic() throws Exception {
    try (MockPveServer server = new MockPveServer()) {
      String path = "/api2/json/nodes/pve1/qemu/100/config";
      server.enqueueGet(
          path, "{\"net0\":\"virtio,bridge=vmbr0\",\"net1\":\"virtio,bridge=vmbr1\"}");
      server.enqueue("PUT", path, 200, "{\"data\":null}");
      Plan plan =
          new ProxmoxEdgeNicAttacher()
              .attach(
                  client(server),
                  "pve1",
                  "100",
                  new Request("TAGGED_NIC", "vmbr1", "vmbr0", null, 120, 8, 8));
      assertEquals("ADD", plan.action());
      assertEquals(2, plan.netIndex());
      assertEquals("virtio,bridge=vmbr0,tag=120,firewall=1", plan.device());
      assertEquals(1, server.countRequests("PUT", path));
      assertTrue(server.lastRequest("PUT", path).body().contains("net2="));
    }
  }

  private static ProxmoxApiClient client(MockPveServer server) {
    return new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"));
  }
}
