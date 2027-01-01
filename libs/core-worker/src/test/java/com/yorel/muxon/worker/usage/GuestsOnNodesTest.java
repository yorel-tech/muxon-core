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
package com.yorel.muxon.worker.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.placement.PlacedVm.HeldDevice;
import com.yorel.muxon.db.placement.PlacementStore.ManagedVm;
import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeUsage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class GuestsOnNodesTest {

  private static final NodeDevices GPUS =
      new NodeDevices("l40s", "NVIDIA L40S", List.of("0000:41:00.0", "0000:42:00.0"));

  private final UUID newVm = UUID.randomUUID();
  private final GuestsOnNodes guests =
      new GuestsOnNodes(
          List.of(
              vm("100", false, new HeldDevice(null, "l40s", null)),
              vm("101", true),
              new ManagedVm(newVm, "web", null, null, false, List.of())));
  private final NodeEntity node = new NodeEntity("pve1");

  private static ManagedVm vm(String externalId, boolean adopted, HeldDevice... devices) {
    return new ManagedVm(
        UUID.randomUUID(), "vm" + externalId, externalId, null, adopted, List.of(devices));
  }

  private static Guest guest(String id, String name, DeviceUse... devices) {
    return new Guest(id, name, 4, 8192, List.of(devices));
  }

  private static NodeUsage reading(List<Guest> guests) {
    return NodeUsage.offline().withGuests(guests).withDevices(List.of(GPUS));
  }

  @Test
  void onlyGuestsThatMuxonDoesNotManageAreCounted() {
    guests.count(
        node,
        reading(
            List.of(
                guest("100", "a"),
                guest("101", "b"),
                guest("102", "vm-" + newVm),
                guest("200", "nas"),
                guest("201", "dns"))));

    assertEquals(2, node.getOtherGuests());
    assertEquals(8, node.getOtherVcpus());
    assertEquals(16384, node.getOtherMemoryMb());
  }

  @Test
  void aReadingWithoutGuestsChangesNothing() {
    node.setOtherGuests(3);
    guests.count(node, NodeUsage.offline());

    assertEquals(3, node.getOtherGuests());
  }

  @Test
  void devicesOfOtherGuestsAreTaken() {
    List<NodeDevices> devices =
        guests.withUse(
            node,
            reading(
                List.of(
                    // Muxon gave it this one, so it is counted elsewhere.
                    guest("100", "a", new DeviceUse("l40s", null)),
                    guest("101", "adopted", new DeviceUse(null, "42:00")),
                    guest("200", "nas", new DeviceUse(null, "0000:01:00.0")))));

    assertEquals(List.of(GPUS.withTaken(1, List.of("0000:42:00.0"))), devices);
  }

  @Test
  void anAdoptedVmCanHaveDevicesOfItsOwnAndOfMuxon() {
    NodeDevices dongles = new NodeDevices("usb:0529:0001", "", List.of("1-1", "1-2", "1-3"));
    GuestsOnNodes adopted =
        new GuestsOnNodes(
            List.of(
                vm(
                    "101",
                    true,
                    new HeldDevice(null, "l40s", null),
                    new HeldDevice(null, "usb:0529:0001", "1-2"))));

    List<DeviceUse> uses =
        List.of(
            new DeviceUse("l40s", null),
            new DeviceUse("l40s", null),
            new DeviceUse(null, "usb:1-1"),
            new DeviceUse(null, "usb:1-2"));
    NodeUsage reading =
        NodeUsage.offline()
            .withGuests(List.of(new Guest("101", "adopted", 4, 8192, uses)))
            .withDevices(List.of(GPUS, dongles));

    assertEquals(
        List.of(GPUS.withTaken(1, List.of()), dongles.withTaken(1, List.of("1-1"))),
        adopted.withUse(node, reading));
  }

  @Test
  void theLastCountStaysWhenTheGuestsWereNotRead() {
    node.setDevices(List.of(GPUS.withTaken(1, List.of())));
    Guest unread = new Guest("200", "nas", 1, 1024, null);

    assertEquals(
        List.of(GPUS.withTaken(1, List.of())), guests.withUse(node, reading(List.of(unread))));
  }

  @Test
  void onlySomeGuestsNeedToBeAskedForTheirDevices() {
    assertFalse(guests.mayHaveOwnDevices(guest("100", "a")));
    assertFalse(guests.mayHaveOwnDevices(guest("102", "vm-" + newVm)));
    assertTrue(guests.mayHaveOwnDevices(guest("101", "adopted")));
    assertTrue(guests.mayHaveOwnDevices(guest("200", "nas")));
  }
}
