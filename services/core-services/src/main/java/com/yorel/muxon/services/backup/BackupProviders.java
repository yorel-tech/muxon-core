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
package com.yorel.muxon.services.backup;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.backup.BackupProvider;
import com.yorel.muxon.providers.proxmox.ProxmoxBackups;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Connects to the backups of a provider. */
@Component
public class BackupProviders {

  private final ProviderRepository providers;

  public BackupProviders(ProviderRepository providers) {
    this.providers = providers;
  }

  /** Empty when the provider does not exist or does not support backups. */
  public Optional<BackupProvider> of(UUID providerId) {
    return providers
        .findById(providerId)
        .filter(provider -> provider.getType() == ProviderType.PROXMOX)
        .map(
            provider ->
                ProxmoxBackups.connect(
                    provider.getEndpoint(), provider.getConnectionCredentials()));
  }
}
