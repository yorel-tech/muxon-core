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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.SchemasIdpSettings;
import com.yorel.muxon.common.Constants;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class SystemSettingsServiceTest {

  private static final UUID SYSTEM_ID = UUID.fromString(Constants.SYSTEM_ID);

  private final OidcIdentityProviderEntity idp = new OidcIdentityProviderEntity();
  private final CacheChanges cacheChanges = mock(CacheChanges.class);
  private final SystemSettingsService service = new SystemSettingsService();

  @BeforeEach
  void setUp() {
    EncryptionUtil.setKey("0123456789abcdef0123456789abcdef");
    IdentityProviderRepository repository = mock(IdentityProviderRepository.class);
    idp.setId(UUID.randomUUID());
    idp.setIsSystem(true);
    OidcMetadata metadata = new OidcMetadata();
    metadata.setClientSecret(EncryptionUtil.encrypt("old"));
    idp.setOidcMetadata(metadata);
    when(repository.findSystemProvider()).thenReturn(List.of(idp));
    ReflectionTestUtils.setField(service, "idpRepository", repository);
    ReflectionTestUtils.setField(service, "cacheChanges", cacheChanges);
  }

  @Test
  void newClientSecretIsStoredEncrypted() {
    service.updateIdpSettings(SYSTEM_ID, new SchemasIdpSettings().clientSecret("new"));

    assertEquals("new", EncryptionUtil.decrypt(idp.getOidcMetadata().getClientSecret()));
    verify(cacheChanges).changedAll(CacheChanges.IDENTITY_PROVIDERS);
  }

  @Test
  void maskedClientSecretKeepsTheStoredOne() {
    service.updateIdpSettings(
        SYSTEM_ID, new SchemasIdpSettings().clientSecret(Constants.MASKED_SECRET));

    assertEquals("old", EncryptionUtil.decrypt(idp.getOidcMetadata().getClientSecret()));
  }
}
