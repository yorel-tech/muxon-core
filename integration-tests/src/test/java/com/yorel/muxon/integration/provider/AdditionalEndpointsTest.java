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
package com.yorel.muxon.integration.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.AdditionalEndpoint;
import com.yorel.muxon.api.model.NodeAddress;
import com.yorel.muxon.api.model.Provider;
import com.yorel.muxon.api.model.ProviderStatus;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.ProviderUpdate;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.ProvidersService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** The further addresses of a Proxmox cluster, stored in PostgreSQL and checked with Proxmox. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class AdditionalEndpointsTest extends StorageIntegrationTestBase {

  @Autowired private ProvidersService service;
  @Autowired private ProviderRepository providers;

  private final FakePveCluster cluster = new FakePveCluster(Duration.ofMillis(1));
  private UUID id;

  @BeforeEach
  void addProvider() {
    ProviderEntity provider = new ProviderEntity();
    provider.setName("pve-" + UUID.randomUUID());
    provider.setType(ProviderType.PROXMOX);
    provider.setStatus(ProviderStatus.ACTIVE.name());
    provider.setEndpoint(url(cluster.port()));
    provider.setCredentials(
        Map.of(
            "username", "root@pam",
            "password", "secret",
            "tlsFingerprint", cluster.fingerprint()));
    id = providers.save(provider).getId();
  }

  @AfterEach
  void stop() {
    providers.deleteById(id);
    cluster.close();
  }

  private static String url(int port) {
    return "https://127.0.0.1:" + port;
  }

  private Provider save(int port, String fingerprint) {
    return service.updateProvider(
        id,
        new ProviderUpdate()
            .additionalEndpoints(
                List.of(new AdditionalEndpoint().endpoint(url(port)).tlsFingerprint(fingerprint))));
  }

  @Test
  void anotherNodeIsStoredAndUsedWhenTheFirstIsGone() {
    int port = cluster.openAnotherAddress();
    save(port, cluster.fingerprint());
    cluster.closeFirstAddress();

    // Neither the password nor any other change needs the node that is down.
    service.updateProvider(id, new ProviderUpdate().name("renamed-" + id));

    assertEquals(
        List.of("pve1", "pve2", "pve3"),
        service.listNodeAddresses(id).stream().map(NodeAddress::getNode).toList());
    assertEquals(
        List.of(new AdditionalEndpoint().endpoint(url(port)).tlsFingerprint(cluster.fingerprint())),
        service.getProvider(id).getAdditionalEndpoints());
  }

  @Test
  void anAddressOfAnotherClusterIsNotStored() {
    try (FakePveCluster other = new FakePveCluster(Duration.ofMillis(1))) {
      var refused =
          assertThrows(
              IllegalArgumentException.class, () -> save(other.port(), other.fingerprint()));

      assertTrue(refused.getMessage().contains("does not belong"), refused.getMessage());
      assertEquals(List.of(), service.getProvider(id).getAdditionalEndpoints());
    }
  }

  @Test
  void anUntrustedCertificateGetsNoPassword() {
    int port = cluster.openAnotherAddress();

    var refused = assertThrows(IllegalArgumentException.class, () -> save(port, null));

    assertTrue(
        refused.getMessage().contains("SHA-256 fingerprint: " + cluster.fingerprint()),
        refused.getMessage());
  }
}
