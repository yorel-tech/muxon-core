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

import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.providers.VmCreationRequest;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProxmoxVmSizeTest {

  @Test
  void vmGetsTheRequestedSizeAndTheDefaultCpuType() {
    Map<String, Object> params = createParams("{\"cpus\":6,\"memorySizeMb\":12288}");

    assertEquals("6", String.valueOf(params.get("cores")));
    assertEquals("12288", String.valueOf(params.get("memory")));
    assertFalse(params.containsKey("cpu"));
  }

  @Test
  void nestedVirtualizationUsesTheHostCpuType() {
    Map<String, Object> params =
        createParams("{\"cpus\":4,\"memorySizeMb\":8192,\"nestedVirtualization\":true}");

    assertEquals("host", params.get("cpu"));
  }

  @Test
  void emptyDiskGetsTheRequestedSize() {
    assertEquals(
        "local-lvm:50.5,format=raw", createParams("{}", "[{\"sizeMb\":51712}]", null).get("scsi0"));
    assertEquals("local-lvm:32,format=raw", createParams("{}", "[]", null).get("scsi0"));
  }

  @Test
  void importedDiskStartsAtTheSizeOfItsImage() {
    assertEquals(
        "local-lvm:0,format=raw,import-from=local:import/disk.qcow2",
        createParams("{}", "[{\"sizeMb\":51200}]", "local:import/disk.qcow2").get("scsi0"));
  }

  private static Map<String, Object> createParams(String compute) {
    return createParams(compute, "[]", null);
  }

  private static Map<String, Object> createParams(String compute, String disks, String image) {
    ProviderEntity provider = new ProviderEntity();
    provider.setId(UUID.randomUUID());
    provider.setEndpoint("https://pve.example.com:8006");
    ProxmoxProviderContext context = new ProxmoxProviderContext(provider, "pve", "1", "local-lvm");
    VmCreationRequest request =
        VmCreationRequest.builder()
            .vmId(UUID.randomUUID())
            .spec("{\"compute\":" + compute + ",\"storage\":{\"disks\":" + disks + "}}")
            .sourceImagePath(image)
            .providerContext(context)
            .build();

    Map<String, Object> params = new HashMap<>();
    new ProxmoxVmProvider(provider.getId(), null, null, null)
        .buildQemuCreateOptions(request, context)
        .populateParams(params);
    return params;
  }
}
