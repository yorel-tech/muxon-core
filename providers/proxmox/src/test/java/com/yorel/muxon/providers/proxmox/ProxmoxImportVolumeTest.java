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

import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProxmoxImportVolumeTest {

  @Test
  void templateDiskResolvesToTheNameItWasUploadedUnder() {
    UUID library = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
    UUID item = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8");
    String disk = "muxon-local-1/content-libraries/" + library + "/" + item + "/disks/disk-0.qcow2";

    assertEquals(
        "local:import/"
            + ProxmoxStorageUploader.encodeMuxonUploadFilename(library, item, "disk-0.qcow2"),
        ProxmoxVmProvider.resolveProxmoxImportFromVolumeId("local-lvm", disk));
  }
}
