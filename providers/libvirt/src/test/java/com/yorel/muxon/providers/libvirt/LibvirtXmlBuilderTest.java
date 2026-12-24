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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LibvirtXmlBuilderTest {

  @Test
  void domainHasTheRequestedSize() {
    String xml =
        LibvirtXmlBuilder.buildDomainXml(
            UUID.randomUUID(), "{\"compute\":{\"cpus\":6,\"memorySizeMb\":12288}}");

    assertTrue(xml.contains("<vcpu>6</vcpu>"), xml);
    assertTrue(xml.contains("<memory unit='MiB'>12288</memory>"), xml);
  }

  @Test
  void bootsTheDiskBeforeTheInstallIso() {
    String xml =
        LibvirtXmlBuilder.buildDomainXml(
            UUID.randomUUID(),
            "{}",
            "/pool/disk.qcow2",
            java.util.List.of(
                new com.yorel.muxon.providers.IsoAttachment(
                    "/pool/fedora.iso",
                    LibvirtXmlBuilder.INSTALL_ISO_DEVICE,
                    false,
                    java.util.Map.of())));

    assertTrue(xml.indexOf("<boot dev='hd'/>") < xml.indexOf("<boot dev='cdrom'/>"), xml);
  }

  @Test
  void attachesEveryDiskInOrder() {
    List<String> paths = IntStream.range(0, 28).mapToObj(i -> "/pool/" + i + ".qcow2").toList();

    String xml =
        LibvirtXmlBuilder.buildDomainXml(
            UUID.randomUUID(), "{}", paths, List.of(), null, false, null);

    assertTrue(xml.contains(disk("/pool/0.qcow2", "vda")), xml);
    assertTrue(xml.contains(disk("/pool/1.qcow2", "vdb")), xml);
    assertTrue(xml.contains(disk("/pool/25.qcow2", "vdz")), xml);
    assertTrue(xml.contains(disk("/pool/26.qcow2", "vdaa")), xml);
    assertTrue(xml.contains(disk("/pool/27.qcow2", "vdab")), xml);
    assertTrue(xml.indexOf("'vda'") < xml.indexOf("'vdb'"), xml);
  }

  private static String disk(String path, String target) {
    return "<source file='" + path + "'/>\n      <target dev='" + target + "' bus='virtio'/>";
  }
}
