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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import com.yorel.muxon.services.OidcUserService;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;

class IdpAccountStatusTest {

  private final IdentityProviderRepository providers = mock(IdentityProviderRepository.class);
  private final CacheChanges changes = new CacheChanges(mock(JdbcOperations.class));
  private final IdpAccountStatus status =
      new IdpAccountStatus(providers, mock(OidcUserService.class), changes);

  @Test
  void aChangedAccountOrIdentityProviderIsAskedAgain() {
    when(providers.findById(any())).thenReturn(Optional.empty());
    IdpUserEntity user = new IdpUserEntity();
    user.setExternalId("alice");
    user.setIdentityProviderId(UUID.randomUUID());

    assertFalse(status.isActive(user));
    assertFalse(status.isActive(user));
    changes.changed(CacheChanges.ACCOUNTS, "bob");
    assertFalse(status.isActive(user));
    verify(providers, times(1)).findById(any());

    changes.changed(CacheChanges.ACCOUNTS, "alice");
    assertFalse(status.isActive(user));
    verify(providers, times(2)).findById(any());

    changes.changedAll(CacheChanges.IDENTITY_PROVIDERS);
    assertFalse(status.isActive(user));
    verify(providers, times(3)).findById(any());
  }
}
