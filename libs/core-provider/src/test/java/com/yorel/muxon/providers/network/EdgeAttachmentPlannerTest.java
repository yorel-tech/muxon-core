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
package com.yorel.muxon.providers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.NicSlot;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Plan;
import com.yorel.muxon.providers.network.EdgeAttachmentPlanner.Request;
import java.util.List;
import org.junit.jupiter.api.Test;

class EdgeAttachmentPlannerTest {

  @Test
  void capacityRejectsBeforeANewNicIsChosen() {
    Request request = new Request("SDN_VNET", "vmbr1", null, "mxsecond", null, 3, 4);
    List<NicSlot> existing =
        List.of(
            new NicSlot(0, "virtio,bridge=vmbr0"),
            new NicSlot(1, "virtio,bridge=vmbr1"),
            new NicSlot(2, "virtio,bridge=mxfirst,firewall=1"));
    Plan plan = EdgeAttachmentPlanner.plan(request, existing);
    assertTrue(plan.rejected());
    assertEquals(-1, plan.netIndex());
    assertEquals("", plan.device());
  }

  @Test
  void existingVnetIsNotDuplicated() {
    Request request = new Request("SDN_VNET", "vmbr1", null, "mx4f7k2q", null, 8, 8);
    List<NicSlot> existing =
        List.of(
            new NicSlot(0, "virtio,bridge=vmbr0"),
            new NicSlot(2, "virtio,bridge=mx4f7k2q,firewall=1"));
    Plan plan = EdgeAttachmentPlanner.plan(request, existing);
    assertEquals("NOOP", plan.action());
    assertEquals(2, plan.netIndex());
  }

  @Test
  void trunkRetryKeepsTheSameNic() {
    Request request = new Request("VLAN_TRUNK", "vmbr1", "vmbr0", null, 120, 8, 8);
    List<NicSlot> existing =
        List.of(
            new NicSlot(0, "virtio,bridge=vmbr9"),
            new NicSlot(1, "virtio,bridge=vmbr1"),
            new NicSlot(2, "virtio,bridge=vmbr0,trunks=120,firewall=1"));
    Plan plan = EdgeAttachmentPlanner.plan(request, existing);
    assertEquals("NOOP", plan.action());
    assertEquals(2, plan.netIndex());
  }

  @Test
  void newTrunkVlanUpdatesTheExistingNic() {
    Request request = new Request("VLAN_TRUNK", "vmbr1", "vmbr0", null, 130, 8, 8);
    List<NicSlot> existing =
        List.of(new NicSlot(2, "virtio,bridge=vmbr0,trunks=120,firewall=1"));
    Plan plan = EdgeAttachmentPlanner.plan(request, existing);
    assertEquals("UPDATE", plan.action());
    assertEquals(2, plan.netIndex());
    assertEquals("virtio,bridge=vmbr0,trunks=120;130,firewall=1", plan.device());
  }
}
