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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.yorel.muxon.api.model.AdditionalEndpoint;
import com.yorel.muxon.api.model.Node;
import com.yorel.muxon.api.model.Provider;
import com.yorel.muxon.api.model.ProviderCreate;
import com.yorel.muxon.api.model.ProviderStatus;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.ProviderUpdate;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ProviderCredentialsTest {

  private static final UUID ID = UUID.randomUUID();
  private static final String FINGERPRINT = "AB".repeat(32);

  @Mock private ProviderRepository providerRepository;
  @Mock private NodeRepository nodeRepository;
  @Mock private ProxmoxClusterCheck clusterCheck;
  @InjectMocks private ProvidersService providersService;
  @InjectMocks private NodesService nodesService;

  private final ProviderEntity provider = new ProviderEntity(ID, "pve");

  @BeforeEach
  void setUp() {
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint("https://pve:8006");
    provider.setStatus(ProviderStatus.ACTIVE.name());
    provider.setCredentials(Map.of("username", "root", "password", "old"));
    lenient().when(providerRepository.findById(ID)).thenReturn(Optional.of(provider));
    lenient().when(providerRepository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void trustingACertificateKeepsTheStoredPassword() {
    Provider updated = patch(Map.of("tlsFingerprint", FINGERPRINT));
    assertEquals(
        Map.of("username", "root", "password", "old", "tlsFingerprint", FINGERPRINT),
        provider.getCredentials());
    assertEquals(Provider.TlsModeEnum.FINGERPRINT, updated.getTlsMode());
  }

  @Test
  void aBlankPasswordMeansUnchangedAndABlankTlsSettingMeansRemoved() {
    patch(Map.of("tlsFingerprint", FINGERPRINT));
    Provider updated = patch(Map.of("password", "", "tlsFingerprint", ""));
    assertEquals(Map.of("username", "root", "password", "old"), provider.getCredentials());
    assertEquals(Provider.TlsModeEnum.SYSTEM, updated.getTlsMode());
  }

  private Provider patchAddresses(AdditionalEndpoint... addresses) {
    return providersService.updateProvider(
        ID, new ProviderUpdate().additionalEndpoints(List.of(addresses)));
  }

  @Test
  void additionalEndpointsAreCheckedWhenTheyChangeOnly() {
    var second = new AdditionalEndpoint().endpoint("https://pve2:8006").tlsFingerprint(FINGERPRINT);
    assertEquals(List.of(second), patchAddresses(second).getAdditionalEndpoints());
    patchAddresses(second);
    patch(Map.of("password", "new"));

    verify(clusterCheck, times(1)).verify(any(), any());
    assertEquals(Map.of("username", "root", "password", "new"), provider.getCredentials());

    assertEquals(List.of(), patchAddresses().getAdditionalEndpoints());
  }

  @Test
  void rejectsAdditionalEndpointsThatCannotBeUsed() {
    assertThrows(
        IllegalArgumentException.class,
        () -> patchAddresses(new AdditionalEndpoint().endpoint("http://pve2:8006")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            patchAddresses(
                new AdditionalEndpoint().endpoint("https://pve2:8006").tlsFingerprint("AB")));
    provider.setType(ProviderType.LIBVIRT);
    assertThrows(
        IllegalArgumentException.class,
        () -> patchAddresses(new AdditionalEndpoint().endpoint("ssh://pve2")));
  }

  @Test
  void rejectsAMalformedFingerprint() {
    assertThrows(IllegalArgumentException.class, () -> patch(Map.of("tlsFingerprint", "AB:CD")));
    assertEquals(Map.of("username", "root", "password", "old"), provider.getCredentials());
  }

  @Test
  void rejectsAnUnencryptedProxmoxEndpoint() {
    ProviderCreate request =
        new ProviderCreate()
            .name("pve2")
            .type(ProviderType.PROXMOX)
            .endpoint("http://pve:8006")
            .credentials(Map.of("username", "root", "password", "p"));
    assertThrows(IllegalArgumentException.class, () -> providersService.createProvider(request));
  }

  @Test
  void nodesAreReturnedWithoutSecrets() {
    NodeEntity entity = new NodeEntity();
    entity.setId(ID);
    entity.setName("kvm1");
    entity.setStatus(Node.StatusEnum.READY);
    entity.setCredentials(
        Map.of("host", "kvm1", "user", "root", "sshPrivateKey", "KEY", "someNewSecret", "x"));
    lenient().when(nodeRepository.findById(ID)).thenReturn(Optional.of(entity));

    assertEquals(Map.of("host", "kvm1", "user", "root"), nodesService.getNode(ID).getCredentials());
  }

  @Test
  void listsOnlyTheNodesOfTheRequestedProvider() {
    NodeEntity own = new NodeEntity();
    own.setId(UUID.randomUUID());
    own.setName("own");
    lenient().when(nodeRepository.findByProviderId(ID)).thenReturn(List.of(own));

    var nodes = nodesService.listNodes(ID, 1, 20, null, null, null, null, null).getItems();

    assertEquals(List.of("own"), nodes.stream().map(Node::getName).toList());
  }

  private Provider patch(Map<String, String> credentials) {
    return providersService.updateProvider(ID, new ProviderUpdate().credentials(credentials));
  }
}
