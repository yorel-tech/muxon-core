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

import com.yorel.muxon.providers.usage.StorageUsage;
import org.junit.jupiter.api.Test;

class LibvirtUsageReaderTest {

  @Test
  void networkPoolHasTheSameKeyOnEveryNode() {
    String onFirst =
        "<pool type='netfs'><source>\n  <host name='nas'/><dir path='/vms'/></source></pool>";
    String onSecond =
        "<pool type=\"netfs\"><source><host name='nas'/>\n<dir path='/vms'/></source></pool>";

    StorageUsage first = LibvirtUsageReader.toUsage("n1", "nfs-a", onFirst, 100, 60);
    StorageUsage second = LibvirtUsageReader.toUsage("n2", "nfs-b", onSecond, 100, 60);

    assertEquals(first, second);
    assertEquals(40, first.usedBytes());
  }

  @Test
  void localPoolIsKeyedByNode() {
    String xml = "<pool type='dir'><source></source></pool>";
    assertEquals(
        new StorageUsage("n1/default", false, 100, 40),
        LibvirtUsageReader.toUsage("n1", "default", xml, 100, 60));
  }
}
