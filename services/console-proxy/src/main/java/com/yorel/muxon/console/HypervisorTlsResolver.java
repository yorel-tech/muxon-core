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

import com.yorel.muxon.common.tls.HypervisorTls;
import com.yorel.muxon.db.model.ConsoleSessionEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import java.net.URI;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Finds the certificate rules for a console session: the ones saved with its provider. */
@Component
public class HypervisorTlsResolver {

  private final ProviderRepository providerRepository;
  private final ConsoleProxyProperties properties;

  public HypervisorTlsResolver(
      ProviderRepository providerRepository, ConsoleProxyProperties properties) {
    this.providerRepository = providerRepository;
    this.properties = properties;
  }

  public HypervisorTls resolve(ConsoleSessionEntity session) {
    if (properties.isTrustAllHypervisorTls()) {
      return HypervisorTls.insecure();
    }
    Map<String, String> credentials =
        session.getProviderId() == null
            ? null
            : providerRepository
                .findById(session.getProviderId())
                .map(provider -> credentials(provider, session.getUpstreamWsUrl()))
                .orElse(null);
    return HypervisorTls.fromCredentials(credentials);
  }

  private static Map<String, String> credentials(ProviderEntity provider, String url) {
    return url == null || url.isBlank()
        ? provider.getCredentials()
        : provider.credentialsFor(URI.create(url.trim()));
  }
}
