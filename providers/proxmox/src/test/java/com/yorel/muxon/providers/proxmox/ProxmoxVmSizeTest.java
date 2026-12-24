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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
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

  @Test
  void everyRequestedDiskIsCreated() {
    Map<String, Object> params =
        createParams("{}", "[{\"sizeMb\":20480},{\"sizeMb\":102400},{\"sizeMb\":512}]", null);

    assertEquals("local-lvm:20,format=raw", params.get("scsi0"));
    assertEquals("local-lvm:100,format=raw", params.get("scsi1"));
    assertEquals("local-lvm:0.5,format=raw", params.get("scsi2"));
    assertFalse(params.containsKey("scsi3"));
    assertEquals("order=scsi0;net0", params.get("boot"));
  }

  @Test
  void disksWithAnImageAreCopiedAndTheRestStartEmpty() {
    Map<String, Object> params =
        createParams(
            "{}",
            "[{\"sizeMb\":20480},{\"sizeMb\":20480},{\"sizeMb\":10240}]",
            "local:import/disk-0.qcow2",
            "local:import/disk-1.qcow2");

    assertEquals(
        "local-lvm:0,format=raw,import-from=local:import/disk-0.qcow2", params.get("scsi0"));
    assertEquals(
        "local-lvm:0,format=raw,import-from=local:import/disk-1.qcow2", params.get("scsi1"));
    assertEquals("local-lvm:10,format=raw", params.get("scsi2"));
  }

  @Test
  void eachDiskGoesOnTheStorageChosenForIt() {
    Map<String, Object> params =
        createParams(
            "{}",
            "[{\"sizeMb\":20480},{\"sizeMb\":10240},{\"sizeMb\":1024}]",
            List.of("fast-zfs", "", "truenas-nfs"),
            "local:import/disk-0.qcow2");

    assertEquals("fast-zfs:0,import-from=local:import/disk-0.qcow2", params.get("scsi0"));
    assertEquals("local-lvm:10,format=raw", params.get("scsi1"));
    assertEquals("truenas-nfs:1", params.get("scsi2"));
  }

  @Test
  void theLargestNumberOfDisksFits() {
    String disks = String.join(",", Collections.nCopies(31, "{\"sizeMb\":1024}"));

    assertEquals(
        "local-lvm:1,format=raw", createParams("{}", "[" + disks + "]", null).get("scsi30"));
  }

  private static Map<String, Object> createParams(String compute) {
    return createParams(compute, "[]", null);
  }

  private static Map<String, Object> createParams(
      String compute, String disks, String image, String... extraImages) {
    return createParams(compute, disks, List.of(), image, extraImages);
  }

  private static Map<String, Object> createParams(
      String compute, String disks, List<String> storage, String image, String... extraImages) {
    ProviderEntity provider = new ProviderEntity();
    provider.setId(UUID.randomUUID());
    provider.setEndpoint("https://pve.example.com:8006");
    ProxmoxProviderContext context = new ProxmoxProviderContext(provider, "pve", "1", "local-lvm");
    VmCreationRequest request =
        VmCreationRequest.builder()
            .vmId(UUID.randomUUID())
            .spec("{\"compute\":" + compute + ",\"storage\":{\"disks\":" + disks + "}}")
            .sourceImagePath(image)
            .extraDiskImagePaths(List.of(extraImages))
            .diskStorageNames(storage)
            .providerContext(context)
            .build();

    Map<String, Object> params = new HashMap<>();
    new ProxmoxVmProvider(provider.getId(), null, null, null)
        .buildQemuCreateOptions(request, context)
        .populateParams(params);
    return params;
  }
}
