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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.VmCreationRequest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxInstallIsoTest {

  private static final String CONFIG = "/api2/json/nodes/pve/qemu/101/config";
  private static final String PATH =
      "muxon-local-1/content-libraries/11111111-1111-1111-1111-111111111111/"
          + "22222222-2222-2222-2222-222222222222/fedora-42.iso";
  private static final String VOLUME = "local:iso/muxon-11111111-22222222-fedora-42.iso";

  private final MockPveServer pve = new MockPveServer();
  private final ProxmoxCdromSlots slots =
      new ProxmoxCdromSlots(
          new ProxmoxApiClient(pve.baseUrl(), Map.of("apiToken", "root@pam!t=secret")));

  @AfterEach
  void stop() {
    pve.close();
  }

  @Test
  void bootsTheDiskFirstAndThenTheInstallIso() {
    Map<String, Object> params = createParams(new IsoAttachment(PATH, null, false, Map.of()));

    assertEquals("order=scsi0;ide0;net0", params.get("boot"));
    assertEquals(VOLUME + ",media=cdrom", params.get("ide0"));
    assertEquals(VOLUME + ",media=cdrom", params.get("sata0"));
  }

  @Test
  void keepsTheOldBootOrderWithoutAnInstallIso() {
    assertEquals("order=scsi0;net0", createParams(null).get("boot"));
  }

  @Test
  void attachesToTheFirstFreeSataDrive() {
    pve.enqueueGet(
        CONFIG, "{\"sata0\":\"local:iso/a.iso,media=cdrom\",\"sata1\":\"none,media=cdrom\"}");
    pve.enqueue("PUT", CONFIG, 200, "{\"data\":null}");

    assertEquals("sata1", slots.attach("pve", 101, VOLUME));
  }

  @Test
  void refusesToEmptyTheSeedDrive() {
    assertThrows(IllegalArgumentException.class, () -> slots.detach("pve", 101, "ide2"));
  }

  private static Map<String, Object> createParams(IsoAttachment installIso) {
    ProviderEntity provider = new ProviderEntity();
    provider.setId(UUID.randomUUID());
    provider.setEndpoint("https://pve.example.com:8006");
    ProxmoxProviderContext context = new ProxmoxProviderContext(provider, "pve", "1", "local-lvm");
    VmCreationRequest request =
        VmCreationRequest.builder()
            .vmId(UUID.randomUUID())
            .spec("{\"compute\":{\"cpus\":2,\"memorySizeMb\":2048}}")
            .providerContext(context)
            .installIso(installIso)
            .isoAttachments(List.of(new IsoAttachment(PATH, null, false, Map.of())))
            .build();
    Map<String, Object> params = new HashMap<>();
    new ProxmoxVmProvider(provider.getId(), null, null, null)
        .buildQemuCreateOptions(request, context)
        .populateParams(params);
    return params;
  }
}
