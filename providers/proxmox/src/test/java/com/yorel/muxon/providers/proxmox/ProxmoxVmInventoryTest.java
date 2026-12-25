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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.Disk;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.ListedVm;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.VmDetails;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmInventoryTest {

  private static final String RESOURCES = "/api2/json/cluster/resources";
  private static final String VM = "/api2/json/nodes/pve1/qemu/100";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxVmInventory inventory =
      ProxmoxVmInventory.connect(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret"));

  @AfterEach
  void onlyReads() {
    assertTrue(pve.requests().stream().allMatch(request -> request.method().equals("GET")));
    pve.close();
  }

  @Test
  void listsVmsByIdWithoutTemplatesAndContainers() {
    pve.enqueueGet(
        RESOURCES,
        """
        [{"type":"qemu","vmid":201,"name":"db","node":"pve2","status":"stopped","maxcpu":4,
          "maxmem":8589934592,"template":0},
         {"type":"lxc","vmid":150,"name":"box","node":"pve1","status":"running"},
         {"type":"qemu","vmid":900,"name":"golden","node":"pve1","status":"stopped","template":1},
         {"type":"qemu","vmid":100,"name":"web","node":"pve1","status":"running","maxcpu":2,
          "maxmem":2147483648,"lock":"backup"},
         {"type":"qemu","vmid":202,"node":"pve2","status":"stopped","lock":"suspended"}]
        """);

    assertEquals(
        List.of(
            new ListedVm(100, "web", "pve1", VmPowerState.ON, 2, 2048, "backup"),
            new ListedVm(201, "db", "pve2", VmPowerState.OFF, 4, 8192, null),
            new ListedVm(202, "vm-202", "pve2", VmPowerState.SUSPENDED, 0, 0, null)),
        inventory.list());
  }

  @Test
  void readsSizeDisksCardsAndAddresses() {
    stub(
        "running",
        """
        {"name":"web","sockets":2,"cores":4,"memory":"current=6144","ostype":"win11",
         "agent":"enabled=1,fstrim_cloned_disks=1","boot":"order=virtio0;ide2;net0",
         "scsi10":"tank:vm-100-disk-3,size=1T","scsi2":"tank:vm-100-disk-2,size=1536K",
         "virtio0":"local-lvm:vm-100-disk-0,iothread=1,size=32G",
         "ide2":"local:iso/debian.iso,media=cdrom,size=600M",
         "ide0":"local-lvm:vm-100-cloudinit,media=cdrom","sata0":"none,media=cdrom",
         "efidisk0":"local-lvm:vm-100-disk-9,size=4M","unused0":"local-lvm:vm-100-disk-8",
         "scsihw":"virtio-scsi-pci",
         "net0":"virtio=BC:24:11:00:00:01,bridge=vmbr0","net1":"virtio=BC:24:11:00:00:02"}
        """);
    pve.enqueueGet(
        VM + "/agent/network-get-interfaces",
        """
        {"result":[{"ip-addresses":[{"ip-address":"127.0.0.1"},{"ip-address":"10.0.0.5"}]}]}
        """);
    pve.enqueueGet(VM + "/agent/get-host-name", "{\"result\":{\"host-name\":\"web.lan\"}}");

    VmDetails vm = inventory.read(100);

    assertEquals("web", vm.name());
    assertEquals("pve1", vm.node());
    assertEquals(VmStatus.ACTIVE, vm.status());
    assertEquals(VmPowerState.ON, vm.powerState());
    assertEquals(8, vm.cpus());
    assertEquals(6144, vm.memoryMb());
    // The boot disk, then scsi2 before scsi10. A part of a MB counts as a whole one.
    assertEquals(
        List.of(32 * 1024, 2, 1024 * 1024), vm.disks().stream().map(Disk::sizeMb).toList());
    assertEquals(2, vm.nicSlots().size());
    assertEquals("windows", vm.osType());
    assertEquals(List.of("10.0.0.5"), vm.ipAddresses());
    assertEquals("web.lan", vm.hostname());
    assertNull(vm.lock());
  }

  @Test
  void usesProxmoxDefaultsAndLeavesTheGuestAgentAloneWhenItIsOff() {
    stub("running", "{\"bootdisk\":\"sata1\",\"sata0\":\"a:0,size=1G\",\"sata1\":\"a:1,size=2G\"}");

    VmDetails vm = inventory.read(100);

    assertEquals("vm-100", vm.name());
    assertEquals(1, vm.cpus());
    assertEquals(512, vm.memoryMb());
    assertEquals(List.of(2048, 1024), vm.disks().stream().map(Disk::sizeMb).toList());
    assertNull(vm.osType());
    assertEquals(List.of(), vm.ipAddresses());
    assertEquals(0, pve.countRequests("GET", VM + "/agent/network-get-interfaces"));
  }

  @Test
  void reportsTemplatesAndWorkInProgress() {
    stub("stopped", "{\"template\":1,\"lock\":\"clone\"}");

    VmDetails vm = inventory.read(100);

    assertTrue(vm.template());
    assertEquals("clone", vm.lock());
    assertEquals(VmStatus.STOPPED, vm.status());
  }

  @Test
  void keepsTheDeviceNumbersOfDisksAndNetworkCards() {
    stub(
        "stopped",
        "{\"scsi0\":\"a:d0,size=1G\",\"scsi2\":\"a:d2,size=2G\",\"boot\":\"order=scsi0\","
            + "\"net3\":\"virtio\",\"net1\":\"virtio\"}");

    VmDetails vm = inventory.read(100);

    assertEquals(List.of(new Disk(0, 1024, false), new Disk(2, 2048, false)), vm.disks());
    assertEquals(List.of(1, 3), vm.nicSlots());
  }

  @Test
  void aBootDiskThatIsNotScsi0IsFixed() {
    stub(
        "stopped",
        "{\"scsi0\":\"a:d0,size=1G\",\"scsi1\":\"a:d1,size=2G\",\"boot\":\"order=scsi1\"}");

    assertEquals(
        List.of(new Disk(1, 2048, true), new Disk(0, 1024, false)), inventory.read(100).disks());
  }

  @Test
  void disksOnOtherBusesAreFixedAndGetANumberThatNoScsiDiskHas() {
    stub(
        "stopped",
        "{\"virtio0\":\"a:d0,size=1G\",\"scsi1\":\"a:d1,size=2G\",\"sata0\":\"a:d2,size=3G\","
            + "\"boot\":\"order=virtio0\"}");

    assertEquals(
        List.of(new Disk(0, 1024, true), new Disk(1, 2048, false), new Disk(2, 3072, true)),
        inventory.read(100).disks());
  }

  @Test
  void refusesADiskOfUnknownSize() {
    stub("stopped", "{\"scsi0\":\"local-lvm:vm-100-disk-0\"}");

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> inventory.read(100));

    assertEquals(
        "Proxmox does not know the size of disk scsi0. Run 'qm disk rescan' on the VM's node and"
            + " try again.",
        refused.getMessage());
  }

  @Test
  void unknownVmIsNotFound() {
    pve.enqueueGet(RESOURCES, "[]");

    ProxmoxApiException missing =
        assertThrows(ProxmoxApiException.class, () -> inventory.read(100));

    assertEquals(ProxmoxApiException.Kind.NOT_FOUND, missing.kind());
  }

  private void stub(String status, String config) {
    pve.enqueueGet(RESOURCES, "[{\"type\":\"qemu\",\"vmid\":100,\"node\":\"pve1\"}]");
    pve.enqueueGet(VM + "/status/current", "{\"status\":\"" + status + "\"}");
    pve.enqueueGet(VM + "/config", config);
  }
}
