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

import org.junit.jupiter.api.Test;

class LibvirtDomainEditsTest {

  private static final String XML =
      "<domain><memory unit='KiB'>2097152</memory>"
          + "<currentMemory unit='KiB'>2097152</currentMemory><vcpu placement='static'>2</vcpu>"
          + "<devices><disk type='file' device='cdrom'><source file='/a.iso'/>"
          + "<target dev='sda'/></disk><disk type='file' device='disk'>"
          + "<source file='/vm.qcow2'/><target dev='vda'/></disk>"
          + "<disk type='file' device='disk'><source file='/vm-disk-1.qcow2'/>"
          + "<target dev='vdb'/></disk></devices></domain>";

  @Test
  void changesOnlyWhatIsAsked() {
    String resized = LibvirtDomainEdits.withSize(XML, 4, null);
    assertTrue(resized.contains(">4</vcpu>"), resized);
    assertTrue(resized.contains("<memory unit='KiB'>2097152</memory>"), resized);

    resized = LibvirtDomainEdits.withSize(XML, null, 4096);
    assertTrue(resized.contains("<memory unit='KiB'>4194304</memory>"), resized);
    assertTrue(resized.contains("<currentMemory unit='KiB'>4194304</currentMemory>"), resized);
    assertTrue(resized.contains(">2</vcpu>"), resized);
  }

  @Test
  void findsTheFileOfADisk() {
    assertEquals("/vm-disk-1.qcow2", LibvirtDomainEdits.diskFile(XML, "vdb"));
    assertThrows(IllegalStateException.class, () -> LibvirtDomainEdits.diskFile(XML, "vdc"));
    assertThrows(IllegalStateException.class, () -> LibvirtDomainEdits.diskFile(XML, "sda"));
  }

  @Test
  void escapesTheSnapshotName() {
    assertTrue(
        LibvirtDomainEdits.snapshotXml("mx1", "a <b> & c")
            .contains("<description>a &lt;b&gt; &amp; c</description>"));
  }

  @Test
  void setsAndRemovesTheCpuWeight() {
    String weighted = LibvirtDomainEdits.withCpuWeight(XML, 404);
    assertTrue(
        weighted.contains("2</vcpu><cputune><shares>404</shares></cputune><devices>"), weighted);
    assertTrue(LibvirtDomainEdits.withCpuWeight(weighted, 7).contains("<shares>7</shares>"));
    assertEquals(XML, LibvirtDomainEdits.withCpuWeight(weighted, null));
    assertEquals(XML, LibvirtDomainEdits.withCpuWeight(XML, null));

    String pinned = XML.replace("<devices>", "<cputune><period>9</period></cputune><devices>");
    assertTrue(
        LibvirtDomainEdits.withCpuWeight(pinned, 5)
            .contains("<cputune><shares>5</shares><period>9</period></cputune>"));
  }
}
