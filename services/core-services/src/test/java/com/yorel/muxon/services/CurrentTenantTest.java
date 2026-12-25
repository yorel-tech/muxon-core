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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.TenantStatus;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.TenantRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CurrentTenantTest {

  private static final String USER = "user-1";

  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final TenantRepository tenants = mock(TenantRepository.class);
  private final TenantsService service = new TenantsService();
  private final TenantEntity acme = tenant("acme");

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "authorizationService", authorization);
    ReflectionTestUtils.setField(service, "tenantRepository", tenants);
    when(tenants.findByNameIgnoreCase("acme")).thenReturn(Optional.of(acme));
    when(tenants.findById(acme.getId())).thenReturn(Optional.of(acme));
  }

  private static TenantEntity tenant(String name) {
    TenantEntity entity = new TenantEntity();
    entity.setId(UUID.randomUUID());
    entity.setName(name);
    entity.setStatus(TenantStatus.ACTIVE);
    return entity;
  }

  @Test
  void slugPicksOneOfSeveralTenants() {
    when(authorization.hasAccessToTenant(USER, acme.getId().toString())).thenReturn(true);

    assertEquals(acme.getId(), service.getCurrentTenantForUser(USER, " Acme ").getId());
  }

  @Test
  void slugOfATenantWithoutAccessIsNotFound() {
    assertThrows(
        EntityNotFoundException.class, () -> service.getCurrentTenantForUser(USER, "acme"));
  }

  @Test
  void unknownSlugIsNotFound() {
    assertThrows(
        EntityNotFoundException.class, () -> service.getCurrentTenantForUser(USER, "nobody"));
  }

  @Test
  void onlyTenantNeedsNoSlug() {
    when(authorization.getTenantsForExternalId(USER)).thenReturn(List.of(acme.getId().toString()));

    assertEquals(acme.getId(), service.getCurrentTenantForUser(USER, null).getId());
  }

  @Test
  void severalTenantsNeedASlug() {
    when(authorization.getTenantsForExternalId(USER))
        .thenReturn(List.of(acme.getId().toString(), UUID.randomUUID().toString()));

    assertThrows(EntityNotFoundException.class, () -> service.getCurrentTenantForUser(USER, null));
  }
}
