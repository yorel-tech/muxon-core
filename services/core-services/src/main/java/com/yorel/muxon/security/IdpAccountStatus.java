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
package com.yorel.muxon.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdentityProviderEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.services.OidcUserService;
import com.yorel.muxon.services.model.OidcUserInfo;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * Asks the identity provider whether an account may still sign in. An API token outlives the
 * sign-in that created it, so disabling or deleting the user there has to stop the token too.
 */
@Component
public class IdpAccountStatus {

  private final IdentityProviderRepository identityProviders;
  private final OidcUserService oidcUsers;
  private final Cache<String, Boolean> active =
      Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(1)).maximumSize(10_000).build();

  public IdpAccountStatus(
      IdentityProviderRepository identityProviders,
      OidcUserService oidcUsers,
      CacheChanges cacheChanges) {
    this.identityProviders = identityProviders;
    this.oidcUsers = oidcUsers;
    cacheChanges.onChange(CacheChanges.ACCOUNTS, this::forget);
    cacheChanges.onChange(CacheChanges.IDENTITY_PROVIDERS, key -> active.invalidateAll());
  }

  /**
   * True if the account exists and is enabled. The answer is kept for a minute.
   *
   * @throws RuntimeException if the identity provider cannot be asked. Nothing is cached then.
   */
  public boolean isActive(IdpUserEntity user) {
    return active.get(user.getExternalId(), id -> ask(user));
  }

  private void forget(String externalId) {
    if (externalId == null) {
      active.invalidateAll();
    } else {
      active.invalidate(externalId);
    }
  }

  private boolean ask(IdpUserEntity user) {
    IdentityProviderEntity provider =
        identityProviders.findById(user.getIdentityProviderId()).orElse(null);
    if (!(provider instanceof OidcIdentityProviderEntity oidc)
        || Boolean.FALSE.equals(provider.getEnabled())) {
      return false;
    }
    OidcMetadata metadata = oidc.getOidcMetadata();
    OidcUserInfo info =
        oidcUsers.getUserByExternalId(
            user.getExternalId(),
            metadata.resolveServerIssuerUri(),
            metadata.getClientId(),
            EncryptionUtil.decrypt(metadata.getClientSecret()));
    return info != null && info.isEnabled();
  }
}
