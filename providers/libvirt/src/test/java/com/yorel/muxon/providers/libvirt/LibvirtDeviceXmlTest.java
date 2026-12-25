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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LibvirtDeviceXmlTest {

  private static final String DOMAIN =
      "<domain><devices>"
          + "<disk type='file' device='disk'><source file='/p/a.qcow2'/>"
          + "<target dev='vda' bus='virtio'/></disk>"
          + "<disk type='file' device='disk'><source file='/p/b.qcow2' index='2'/>"
          + "<target dev='vdb' bus='virtio'/></disk>"
          + "<interface type='network'><mac address='52:54:00:00:00:01'/></interface>"
          + "<interface type='bridge'><mac address='02:aa:bb:cc:dd:ee'/></interface>"
          + "</devices></domain>";

  @Test
  void findsADiskByItsTargetAndItsFile() {
    String disk = LibvirtDeviceXml.findDisk(DOMAIN, "vdb").orElseThrow();

    assertEquals("/p/b.qcow2", LibvirtDeviceXml.sourceFile(disk).orElseThrow());
    assertTrue(LibvirtDeviceXml.findDisk(DOMAIN, "vdc").isEmpty());
  }

  @Test
  void findsAnAddedCardByItsMacAddress() {
    assertTrue(
        LibvirtDeviceXml.findNic(DOMAIN, "02:AA:BB:CC:DD:EE", 0, 2)
            .orElseThrow()
            .contains("bridge"));
    assertTrue(LibvirtDeviceXml.findNic(DOMAIN, "02:00:00:00:00:00", 0, 2).isEmpty());
  }

  @Test
  void findsAnOriginalCardByPositionOnlyWhileAllCardsAreThere() {
    assertTrue(LibvirtDeviceXml.findNic(DOMAIN, null, 0, 2).orElseThrow().contains(":01"));
    assertTrue(LibvirtDeviceXml.findNic(DOMAIN, null, 0, 3).isEmpty());
  }

  @Test
  void domainGetsOneInterfacePerAttachment() {
    String xml =
        LibvirtXmlBuilder.buildDomainXmlWithNics(
            UUID.randomUUID(),
            "{\"compute\":{\"cpus\":1,\"memorySizeMb\":512}}",
            List.of("/p/a.qcow2"),
            List.of(),
            null,
            false,
            List.of(
                ResolvedNicAttachment.bridge("br1"), ResolvedNicAttachment.network("tenant-net")));

    assertTrue(xml.indexOf("bridge='br1'") > 0);
    assertTrue(xml.indexOf("network='tenant-net'") > xml.indexOf("bridge='br1'"));
  }
}
