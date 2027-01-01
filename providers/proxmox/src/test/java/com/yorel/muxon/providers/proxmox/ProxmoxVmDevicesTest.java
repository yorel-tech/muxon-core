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

import com.yorel.muxon.providers.AttachedDevice;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmDevicesTest {

  private static final String VM = "/api2/json/nodes/pve/qemu/101";
  private static final String RULES = VM + "/firewall/rules";
  private static final String BOOT = "\"scsi0\":\"ceph:vm-101-disk-0,size=20G\"";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxVmDevices devices =
      new ProxmoxVmDevices(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")));

  @AfterEach
  void stop() {
    pve.close();
  }

  @Test
  void addsADiskOnTheBootDisksStorage() {
    pve.enqueueGet(VM + "/config", "{" + BOOT + "}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");

    devices.addDisk("pve", 101, 1, 2048, null);

    String body = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(body.contains("scsi1=ceph%3A2"), body);
  }

  @Test
  void addsADiskNextToABootDiskOnAnotherBus() {
    pve.enqueueGet(VM + "/config", "{\"virtio0\":\"fast:d0,size=1G\",\"boot\":\"order=virtio0\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");

    devices.addDisk("pve", 101, 1, 2048, null);

    String body = pve.lastRequest("PUT", VM + "/config").body();
    assertTrue(body.contains("scsi1=fast%3A2"), body);
  }

  @Test
  void doesNotOverwriteADiskInTheSlot() {
    pve.enqueueGet(VM + "/config", "{" + BOOT + "}");

    assertThrows(IllegalStateException.class, () -> devices.addDisk("pve", 101, 0, 1024, null));

    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void takesBackAChangeTheRunningVmCannotTake() {
    pve.enqueueGet(VM + "/config", "{" + BOOT + "}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[{\"key\":\"scsi1\",\"pending\":\"ceph:1\"}]");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> devices.addDisk("pve", 101, 1, 1024, "ceph"));

    assertTrue(refused.getMessage().contains("Stop the VM"), refused.getMessage());
    assertTrue(pve.lastRequest("PUT", VM + "/config").body().contains("revert=scsi1"));
  }

  @Test
  void removingADiskDestroysItsVolume() {
    pve.enqueueGet(VM + "/config", "{" + BOOT + ",\"scsi1\":\"ceph:vm-101-disk-1,size=2G\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    pve.enqueueGet(VM + "/config", "{" + BOOT + ",\"unused0\":\"ceph:vm-101-disk-1\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    devices.removeDisk("pve", 101, 1);

    assertTrue(pve.lastRequest("PUT", VM + "/config").body().contains("delete=unused0"));
  }

  @Test
  void removingADiskThatIsGoneChangesNothing() {
    pve.enqueueGet(VM + "/config", "{" + BOOT + "}");

    devices.removeDisk("pve", 101, 1);

    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void refusesToRemoveTheBootDisk() {
    assertThrows(IllegalArgumentException.class, () -> devices.removeDisk("pve", 101, 0));
  }

  @Test
  void addsANetworkCardInItsSlot() {
    pve.enqueueGet(VM + "/config", "{\"net0\":\"virtio=AA,bridge=vmbr0\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");

    devices.addNic("pve", 101, 1, "virtio,bridge=vnet1");

    assertTrue(pve.lastRequest("PUT", VM + "/config").body().startsWith("net1="));
  }

  @Test
  void removingANetworkCardRemovesItsFirewallRules() {
    pve.enqueueGet(VM + "/config", "{\"net1\":\"virtio=BB,bridge=vnet1\"}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    pve.enqueueGet(
        RULES,
        "[{\"pos\":0,\"type\":\"in\",\"action\":\"g\",\"iface\":\"net0\"},"
            + "{\"pos\":1,\"type\":\"in\",\"action\":\"g\",\"iface\":\"net1\"}]");
    pve.enqueue("DELETE", RULES + "/1", 200, "{\"data\":null}");

    devices.removeNic("pve", 101, 1);

    assertEquals(1, pve.countRequests("DELETE", RULES + "/1"));
    assertEquals(0, pve.countRequests("DELETE", RULES + "/0"));
  }

  private static final AttachedDevice DONGLE =
      new AttachedDevice("dongle", "usb:dongle-a", null, null);
  private static final AttachedDevice GPU = new AttachedDevice("gpu", "l40s", null, null);

  private String add(String config, AttachedDevice device, int number) {
    pve.enqueueGet(VM + "/config", config);
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    assertEquals(number, devices.addDevice("pve", 101, device));
    return pve.lastRequest("PUT", VM + "/config").body();
  }

  @Test
  void aDeviceGetsTheLowestFreeNumber() {
    assertEquals(
        "usb1=mapping%3Ddongle-a", add("{\"usb0\":\"spice\",\"usb2\":\"mapping=x\"}", DONGLE, 1));
  }

  @Test
  void onlyAVmWithAModernMachineGetsPciExpress() {
    assertEquals("hostpci0=mapping%3Dl40s", add("{}", GPU, 0));
    assertEquals(
        "hostpci0=mapping%3Dl40s%2Cpcie%3D1", add("{\"machine\":\"pc-q35-10.1\"}", GPU, 0));
  }

  @Test
  void aVmCanBeFull() {
    String full =
        java.util.stream.IntStream.range(0, 14)
            .mapToObj(i -> "\"usb" + i + "\":\"mapping=m" + i + "\"")
            .collect(java.util.stream.Collectors.joining(",", "{", "}"));
    pve.enqueueGet(VM + "/config", full);

    assertThrows(IllegalStateException.class, () -> devices.addDevice("pve", 101, DONGLE));
    assertEquals(0, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void aUsbDeviceThatTheRunningVmCannotTakeIsTakenBack() {
    pve.enqueueGet(VM + "/config", "{}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[{\"key\":\"usb0\",\"pending\":\"mapping=dongle-a\"}]");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    assertThrows(IllegalStateException.class, () -> devices.addDevice("pve", 101, DONGLE));
    assertEquals("revert=usb0", pve.lastRequest("PUT", VM + "/config").body());
  }

  @Test
  void aRepeatedAddOfADeviceKeepsItsNumber() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    saved.run(() -> add("{}", DONGLE, 0));
    pve.enqueueGet(VM + "/config", "{\"usb0\":\"mapping=dongle-a\"}");
    pve.enqueueGet(VM + "/pending", "[]");

    saved.run(() -> assertEquals(0, devices.addDevice("pve", 101, DONGLE)));

    assertEquals(1, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void onlyTheRightDeviceIsRemoved() {
    String config =
        "{\"hostpci0\":\"mapping=l40s\",\"hostpci1\":\"mapping=l40s,pcie=1\","
            + "\"usb3\":\"mapping=dongle-a\"}";
    pve.enqueueGet(VM + "/config", config);
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    devices.removeDevice("pve", 101, new AttachedDevice("gpu", "l40s", null, 1));
    assertEquals("delete=hostpci1", pve.lastRequest("PUT", VM + "/config").body());

    // Somebody moved it in Proxmox. A USB mapping is there only once.
    pve.enqueueGet(VM + "/config", config);
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    devices.removeDevice("pve", 101, new AttachedDevice("dongle", "usb:dongle-a", null, 0));
    assertEquals("delete=usb3", pve.lastRequest("PUT", VM + "/config").body());

    // It is gone, and its number belongs to another device.
    pve.enqueueGet(VM + "/config", config);
    devices.removeDevice("pve", 101, new AttachedDevice("nic", "x710", null, 0));
    assertEquals(2, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void aRepeatedAddKeepsTheDeviceOfTheAttemptBefore() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    pve.enqueueGet(VM + "/config", "{" + BOOT + "}");
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");
    pve.enqueueGet(VM + "/pending", "[]");
    saved.run(() -> devices.addDisk("pve", 101, 1, 2048, null));

    pve.enqueueGet(VM + "/config", "{" + BOOT + ",\"scsi1\":\"ceph:vm-101-disk-1,size=2G\"}");
    pve.enqueueGet(VM + "/pending", "[]");
    saved.run(() -> devices.addDisk("pve", 101, 1, 2048, null));

    assertEquals(1, pve.countRequests("PUT", VM + "/config"));
  }

  @Test
  void aRepeatedRemovalDestroysTheVolumeThatWasOnlyDetached() {
    SavedCheckpoint saved =
        new SavedCheckpoint(Map.of("removingDisk", "ceph:vm-101-disk-1,size=2G"));
    String detached = "{" + BOOT + ",\"unused0\":\"ceph:vm-101-disk-1\"}";
    pve.enqueueGet(VM + "/config", detached);
    pve.enqueueGet(VM + "/config", detached);
    pve.enqueue("PUT", VM + "/config", 200, "{\"data\":null}");

    saved.run(() -> devices.removeDisk("pve", 101, 1));

    assertTrue(pve.lastRequest("PUT", VM + "/config").body().contains("delete=unused0"));
  }
}
