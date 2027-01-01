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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.usage.DeviceUse;
import com.yorel.muxon.providers.usage.Guest;
import com.yorel.muxon.providers.usage.NodeDevices;
import com.yorel.muxon.providers.usage.NodeHardware;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reads what a host of libvirt 9 sends. */
class LibvirtHardwareTest {

  private static final String CPU =
      """
      <cpu><arch>x86_64</arch><model>Skylake-Client-IBRS</model><vendor>Intel</vendor>
      <feature name='ds'/></cpu>
      """;

  @Test
  void theFlagsComeFromTheExpandedCpu() {
    NodeHardware hardware =
        LibvirtHardware.hardware(
            2,
            LibvirtHardware.parse(CPU),
            LibvirtHardware.parse(
                "<cpu><model>Skylake-Client-IBRS</model><feature name='sse4.1'/>"
                    + "<feature policy='require' name='avx2'/></cpu>"));

    assertEquals(2, hardware.cpuSockets());
    assertEquals("INTEL", hardware.cpuVendor());
    assertEquals(List.of("sse4_1", "avx2"), hardware.cpuFlags());
    assertTrue(hardware.cpuModels().contains("Skylake-Client-IBRS"));
    assertTrue(hardware.cpuModels().contains("SapphireRapids"));
  }

  @Test
  void withoutTheExpandedCpuTheFlagsAreUnknown() {
    assertNull(LibvirtHardware.hardware(1, LibvirtHardware.parse(CPU), null).cpuFlags());
  }

  @Test
  void devicesAreGroupedByVendorAndProduct() {
    List<NodeDevices> devices =
        LibvirtHardware.devices(
            List.of(
                pci("0x030200", 65, true, "0x26b9", "AD102GL [L40S]"),
                pci("0x030200", 66, true, "0x26b9", "AD102GL [L40S]"),
                pci("0x060400", 1, true, "0x1111", "PCI bridge"),
                pci("0x010802", 2, false, "0x2222", "without an IOMMU group")));

    assertEquals(
        List.of(
            new NodeDevices(
                "10de:26b9",
                "NVIDIA Corporation AD102GL [L40S]",
                List.of("0000:41:00.0", "0000:42:00.0"))),
        devices);
  }

  private static String pci(
      String type, int bus, boolean iommu, String product, String productName) {
    return """
        <device><name>pci_x</name><capability type='pci'>
          <class>%s</class><domain>0</domain><bus>%d</bus><slot>0</slot><function>0</function>
          <product id='%s'>%s</product><vendor id='0x10de'>NVIDIA Corporation</vendor>%s
        </capability></device>
        """
        .formatted(
            type, bus, product, productName, iommu ? "<iommuGroup number='7'></iommuGroup>" : "");
  }

  private static final LibvirtUsb DONGLE =
      new LibvirtUsb(1, 2, "1-2", "0529:0001", "Aladdin HASP copy protection dongle");

  @Test
  void usbDevicesAreKnownByTheirPort() {
    LibvirtUsb dongle =
        LibvirtUsb.read(
            """
            <device><name>usb_1_2</name><path>/sys/devices/pci0000:00/0000:00:14.0/usb1/1-2</path>
              <capability type='usb_device'><bus>1</bus><device>2</device>
              <product id='0x0001'>HASP copy protection dongle</product>
              <vendor id='0x0529'>Aladdin</vendor></capability></device>
            """);
    LibvirtUsb controller =
        LibvirtUsb.read(
            """
            <device><name>usb_usb1</name><path>/sys/devices/pci0000:00/0000:00:14.0/usb1</path>
              <capability type='usb_device'><bus>1</bus><device>1</device>
              <product id='0x0002'>2.0 root hub</product>
              <vendor id='0x1d6b'>Linux Foundation</vendor></capability></device>
            """);

    assertEquals(DONGLE, dongle);
    assertNull(controller);
    assertEquals(
        List.of(
            new NodeDevices(
                "usb:0529:0001", "Aladdin HASP copy protection dongle", List.of("1-2", "1-4.1"))),
        LibvirtHardware.usbDevices(
            List.of(DONGLE, new LibvirtUsb(1, 9, "1-4.1", "0529:0001", ""))));
  }

  @Test
  void aGuestIsReadWithItsDevices() {
    Guest guest =
        LibvirtHardware.guest(
            """
            <domain type='kvm'><name>nas</name><memory unit='KiB'>8388608</memory>
              <vcpu placement='static'>4</vcpu><devices>
              <hostdev mode='subsystem' type='pci' managed='yes'><source>
                <address domain='0x0000' bus='0x41' slot='0x00' function='0x0'/></source></hostdev>
              <hostdev mode='subsystem' type='usb'><source><address bus='1' device='2'/></source>
              </hostdev>
              <hostdev mode='subsystem' type='usb'><source><address bus='1' port='4.1'/></source>
              </hostdev>
              <hostdev mode='subsystem' type='usb'><source><vendor id='0x0529'/>
                <product id='0x0001'/></source></hostdev>
              <hostdev mode='subsystem' type='scsi'><source/></hostdev></devices></domain>
            """,
            List.of(DONGLE));

    assertEquals(
        new Guest(
            "nas",
            "nas",
            4,
            8192,
            List.of(
                new DeviceUse(null, "0000:41:00.0"),
                new DeviceUse(null, "usb:1-2"),
                new DeviceUse(null, "usb:1-4.1"),
                new DeviceUse("usb:0529:0001", null))),
        guest);
  }
}
