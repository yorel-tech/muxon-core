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
package com.yorel.muxon.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.common.tls.HypervisorTls;
import com.yorel.muxon.db.model.ConsoleSessionEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HypervisorTlsResolverTest {

  private final ProviderRepository providers = mock(ProviderRepository.class);
  private final ConsoleProxyProperties properties = new ConsoleProxyProperties();
  private final HypervisorTlsResolver resolver = new HypervisorTlsResolver(providers, properties);
  private final ConsoleSessionEntity session = new ConsoleSessionEntity();

  @Test
  void verifiesByDefault() {
    assertEquals(HypervisorTls.Mode.SYSTEM, resolver.resolve(session).mode());
  }

  @Test
  void usesTheProvidersTrustedCertificate() {
    ProviderEntity provider = new ProviderEntity(UUID.randomUUID(), "pve");
    provider.setCredentials(Map.of(HypervisorTls.FINGERPRINT_KEY, "AB".repeat(32)));
    when(providers.findById(provider.getId())).thenReturn(Optional.of(provider));
    session.setProviderId(provider.getId());

    assertEquals(HypervisorTls.Mode.FINGERPRINT, resolver.resolve(session).mode());
  }

  @Test
  void aConsoleOnAnotherNodeIsNotCheckedWithTheFingerprintOfTheFirst() {
    ProviderEntity provider = new ProviderEntity(UUID.randomUUID(), "pve");
    provider.setCredentials(Map.of(HypervisorTls.FINGERPRINT_KEY, "AB".repeat(32)));
    provider.setAdditionalEndpoints(
        List.of(
            new ProviderEntity.AdditionalEndpoint("https://pve2", null),
            new ProviderEntity.AdditionalEndpoint("https://pve3:8006", "CD".repeat(32))));
    when(providers.findById(provider.getId())).thenReturn(Optional.of(provider));
    session.setProviderId(provider.getId());

    session.setUpstreamWsUrl("wss://pve2:8006/api2/json/x?port=5900");
    assertEquals(HypervisorTls.Mode.SYSTEM, resolver.resolve(session).mode());
    session.setUpstreamWsUrl("wss://pve3:8006/api2/json/x?port=5900");
    assertEquals(HypervisorTls.Mode.FINGERPRINT, resolver.resolve(session).mode());
  }

  @Test
  void acceptsEverythingOnlyWhenTheOperatorSaysSo() {
    properties.setTrustAllHypervisorTls(true);
    assertEquals(HypervisorTls.Mode.INSECURE, resolver.resolve(session).mode());
  }
}
