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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxHardwareReaderTest {

  private static final String STATUS = "/api2/json/nodes/pve1/status";
  private static final String MODELS = "/api2/json/nodes/pve1/capabilities/qemu/cpu";
  private static final String MAPPINGS = "/api2/json/cluster/mapping/pci";
  private static final String USB_MAPPINGS = "/api2/json/cluster/mapping/usb";
  private static final String CONFIG = "/api2/json/nodes/pve1/qemu/900/config";

  private final MockPveServer server = new MockPveServer();
  private final ProxmoxHardwareReader reader =
      ProxmoxHardwareReader.connect(server.baseUrl(), Map.of("apiToken", "t"));

  @AfterEach
  void tearDown() {
    server.close();
  }

  @Test
  void readsWhatTheCpusCanDo() {
    server.enqueueGet(
        STATUS,
        "{\"cpuinfo\":{\"sockets\":2,\"model\":\"AMD EPYC 9354 32-Core Processor\","
            + "\"flags\":\"fpu sse4_1 avx512f\"}}");
    server.enqueueGet(MODELS, "[{\"name\":\"x86-64-v3\"},{\"name\":\"host\"},{\"name\":\"EPYC\"}]");

    assertEquals(
        Optional.of(
            new NodeHardware(
                2, "AMD", List.of("fpu", "sse4_1", "avx512f"), List.of("EPYC", "x86-64-v3"))),
        reader.read("pve1"));
  }

  @Test
  void aNodeThatOnlyGivesItsSocketsHasNoKnownFlags() {
    server.enqueueGet(STATUS, "{\"cpuinfo\":{\"cpus\":32,\"cores\":8,\"sockets\":2}}");

    NodeHardware hardware = reader.read("pve1").orElseThrow();

    assertEquals(2, hardware.cpuSockets());
    assertEquals(null, hardware.cpuFlags());
  }

  @Test
  void aNodeThatDoesNotSayIsUnknown() {
    server.enqueueGet(STATUS, "{\"cpuinfo\":{\"cpus\":32}}");
    assertEquals(Optional.empty(), reader.read("pve1"));
  }

  @Test
  void aNodeThatCannotBeReadIsUnknown() {
    server.enqueue("GET", STATUS, 403, "{}");
    assertEquals(Optional.empty(), reader.read("pve1"));
  }

  @Test
  void listsTheMappedDevicesOfEachNode() {
    server.enqueueGet(
        MAPPINGS,
        "[{\"id\":\"gpu\",\"description\":\"L40S\",\"map\":["
            + "\"id=10de:26b9,iommugroup=4,node=pve1,path=0000:01:00.0\","
            + "\"id=10de:26b9,iommugroup=5,node=pve1,path=0000:02:00.0\","
            + "\"id=10de:26b9,node=pve2,path=0000:01:00.0\"]},"
            + "{\"id\":\"nic\",\"map\":[\"node=pve1,path=0000:05:00.0\"]}]");

    Map<String, List<NodeDevices>> devices = reader.mappedDevices().orElseThrow();

    assertEquals(
        List.of(
            new NodeDevices("gpu", "L40S", List.of("0000:01:00.0", "0000:02:00.0")),
            new NodeDevices("nic", null, List.of("0000:05:00.0"))),
        devices.get("pve1"));
    assertEquals(
        List.of(new NodeDevices("gpu", "L40S", List.of("0000:01:00.0"))), devices.get("pve2"));
  }

  @Test
  void mappingsThatCannotBeReadAreUnknownAndNotGone() {
    server.enqueue("GET", MAPPINGS, 403, "{}");
    assertTrue(reader.mappedDevices().isEmpty());
  }

  @Test
  void usbDevicesThatAreUnpluggedHaveNoAddress() {
    String maps =
        "\"map\":[\"node=pve1,id=0529:0001,path=1-2.4\",\"node=pve2,id=0529:0001,path=1-1\"]";
    server.enqueueGet(
        USB_MAPPINGS, "[{\"id\":\"dongle-a\"," + maps + "},{\"id\":\"scanner\",\"map\":[]}]");
    server.enqueueGet(
        USB_MAPPINGS,
        "[{\"id\":\"dongle-a\",\"description\":\"CAD\","
            + maps
            + ",\"errors\":[]},"
            + "{\"id\":\"scanner\",\"map\":[],"
            + "\"errors\":[{\"severity\":\"warning\",\"message\":\"No mapping for node\"}]}]");
    server.enqueueGet(
        USB_MAPPINGS,
        "[{\"id\":\"dongle-a\","
            + maps
            + ",\"errors\":"
            + "[{\"severity\":\"error\",\"message\":\"Invalid configuration: not found\"}]}]");

    assertEquals(
        Map.of(
            "pve1",
            List.of(new NodeDevices("usb:dongle-a", "CAD", List.of("1-2.4/0529:0001"))),
            "pve2",
            List.of(new NodeDevices("usb:dongle-a", null, List.of())),
            "pve3",
            List.of()),
        reader.mappedUsbDevices(List.of("pve1", "pve2", "pve3")));
  }

  @Test
  void usbMappingsThatCannotBeReadAreUnknown() {
    server.enqueue("GET", USB_MAPPINGS, 403, "{}");
    assertEquals(Map.of(), reader.mappedUsbDevices(List.of("pve1")));
  }

  @Test
  void readsTheUsbDevicesOfAGuest() {
    server.enqueueGet(
        CONFIG,
        "{\"usb0\":\"mapping=dongle-a\",\"usb1\":\"host=1-2.4,usb3=1\",\"usb2\":\"spice\","
            + "\"usb3\":\"0x0529:0x0001\",\"usb4\":\"host=1-2\"}");

    List<DeviceUse> uses = reader.devicesOf("pve1", "900").orElseThrow();

    NodeDevices dongle = new NodeDevices("usb:dongle-a", null, List.of("1-2.4/0529:0001"));
    assertEquals(4, uses.size());
    assertEquals(
        List.of(
            new DeviceUse("usb:dongle-a", null),
            new DeviceUse(null, "usb:1-2.4"),
            new DeviceUse(null, "usb:0529:0001")),
        uses.stream().filter(dongle::isUsedBy).toList());
    // A PCI mapping can have the same name.
    assertFalse(new NodeDevices("dongle-a", null, List.of("01:00.0")).isUsedBy(uses.getFirst()));
  }

  @Test
  void readsTheDevicesOfAGuestByMappingAndByAddress() {
    server.enqueueGet(
        CONFIG,
        "{\"hostpci0\":\"mapping=gpu,pcie=1\",\"hostpci1\":\"01:00,pcie=1\","
            + "\"hostpci2\":\"host=0000:05:00.0\",\"net0\":\"virtio\"}");

    List<DeviceUse> uses = reader.devicesOf("pve1", "900").orElseThrow();

    assertEquals(3, uses.size());
    assertTrue(uses.contains(new DeviceUse("gpu", null)));
    NodeDevices gpus = new NodeDevices("gpu", null, List.of("0000:01:00.0", "0000:02:00.0"));
    assertTrue(gpus.isUsedBy(new DeviceUse(null, "01:00")));
    assertEquals("0000:01:00.0", gpus.addressOf(new DeviceUse(null, "01:00")));
    assertFalse(gpus.isUsedBy(new DeviceUse(null, "0000:05:00.0")));
    assertTrue(uses.contains(new DeviceUse(null, "0000:05:00.0")));
  }
}
