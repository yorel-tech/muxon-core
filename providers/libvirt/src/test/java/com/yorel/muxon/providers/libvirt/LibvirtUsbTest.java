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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.AttachedDevice;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LibvirtUsbTest {

  private static final long OLD = 10_000_000;
  private static final AttachedDevice DEVICE =
      new AttachedDevice("dongle", "usb:0529:0001", "1-4.1", null);
  private static final LibvirtUsb PLUGGED = new LibvirtUsb(1, 7, "1-4.1", "0529:0001", "Dongle");
  private static final LibvirtUsb TWIN = new LibvirtUsb(1, 8, "1-2", "0529:0001", "Dongle");

  @Test
  void aNewLibvirtFindsTheDeviceByItsPort() {
    assertEquals(
        "<hostdev mode='subsystem' type='usb' managed='yes'><source><vendor id='0x0529'/>"
            + "<product id='0x0001'/><address bus='1' port='4.1'/></source></hostdev>",
        LibvirtUsb.xml(DEVICE, List.of(TWIN, PLUGGED), LibvirtUsb.NAMES_PORTS));
  }

  @Test
  void anOldLibvirtTakesTheOnlyOne() {
    assertTrue(!LibvirtUsb.xml(DEVICE, List.of(PLUGGED), OLD).contains("address"));
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> LibvirtUsb.xml(DEVICE, List.of(PLUGGED, TWIN), OLD))
            .getMessage()
            .contains("libvirt 12.1"));
  }

  @Test
  void anUnpluggedDeviceOrAnotherOneInItsPortIsRefused() {
    LibvirtUsb other = new LibvirtUsb(1, 7, "1-4.1", "dead:beef", "Another");
    for (List<LibvirtUsb> plugged : List.of(List.<LibvirtUsb>of(), List.of(other), List.of(TWIN))) {
      assertThrows(
          IllegalStateException.class,
          () -> LibvirtUsb.xml(DEVICE, plugged, LibvirtUsb.NAMES_PORTS));
    }
  }

  @Test
  void namesThatAreNotUsbNeverReachTheXml() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LibvirtUsb.xml(new AttachedDevice("x", "usb:'/><x", "1-2", null), List.of(), OLD));
  }

  @Test
  void theDeviceIsFoundInARunningVmByItsNumber() {
    String other = "<hostdev type='usb'><source><address bus='1' device='8'/></source></hostdev>";
    String wanted =
        "<hostdev type='usb'><source><address bus='1' device='7'/></source><alias/></hostdev>";

    assertEquals(
        Optional.of(wanted),
        LibvirtDeviceXml.findHostDevice(other + wanted, DEVICE, List.of(PLUGGED, TWIN)));
    assertEquals(
        Optional.empty(), LibvirtDeviceXml.findHostDevice(other, DEVICE, List.of(PLUGGED, TWIN)));
  }
}
