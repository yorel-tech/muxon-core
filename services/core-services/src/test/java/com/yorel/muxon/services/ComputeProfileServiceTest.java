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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ComputeProfile;
import com.yorel.muxon.api.model.ComputeProfileCreate;
import com.yorel.muxon.api.model.ComputeProfileUpdate;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.CpuSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.Spec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ComputeProfileEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.ComputeProfileRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.placement.PlacementPolicy;
import com.yorel.muxon.services.placement.VmPlacementsForTests;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class ComputeProfileServiceTest {

  private static final String TWO_BY_FOUR = "{\"cpu\":{\"cores\":2},\"memory\":{\"sizeMb\":4096}}";

  private final UUID ownTenant = UUID.randomUUID();
  private final UUID ownGrant = UUID.randomUUID();
  private final UUID otherGrant = UUID.randomUUID();

  private final ComputeProfileRepository profiles = mock(ComputeProfileRepository.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final AuthorizationService authorization = mock(AuthorizationService.class);
  private final ComputeProfileService service = new ComputeProfileService();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(service, "computeProfileRepository", profiles);
    ReflectionTestUtils.setField(service, "grantRepository", grants);
    ReflectionTestUtils.setField(service, "authorizationService", authorization);
    ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());

    TenantDatacenterGrantEntity own = grant(ownGrant, ownTenant);
    TenantDatacenterGrantEntity other = grant(otherGrant, UUID.randomUUID());
    when(grants.findById(ownGrant)).thenReturn(Optional.of(own));
    when(grants.findById(otherGrant)).thenReturn(Optional.of(other));
    when(grants.findByIdAndTenant_Id(ownGrant, ownTenant)).thenReturn(Optional.of(own));
    when(authorization.isAllowedForTenant(any(), any(), eq(ownTenant.toString()))).thenReturn(true);

    UserPrincipal user = mock(UserPrincipal.class);
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(user, null));
  }

  @AfterEach
  void clearUser() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void profileGivesTheSizeOfTheVm() {
    UUID id = profile(ownGrant, TWO_BY_FOUR);

    ComputeSpec size = service.applyProfile(id, ownGrant, null);

    assertEquals(2, size.getCpus());
    assertEquals(4096, size.getMemorySizeMb());
    assertNull(size.getNestedVirtualization());
  }

  @Test
  void requestedValuesOverrideTheProfile() {
    UUID id =
        profile(
            null,
            "{\"cpu\":{\"cores\":2,\"type\":\"HOST_PASSTHROUGH\"},\"memory\":{\"sizeMb\":4096}}");

    ComputeSpec size = service.applyProfile(id, ownGrant, new ComputeSpec().memorySizeMb(6144));
    assertEquals(2, size.getCpus());
    assertEquals(6144, size.getMemorySizeMb());
    assertTrue(size.getNestedVirtualization());

    ComputeSpec off = new ComputeSpec().nestedVirtualization(false);
    assertEquals(false, service.applyProfile(id, ownGrant, off).getNestedVirtualization());
  }

  @Test
  void countsEverySocketAndThread() {
    UUID id = profile(ownGrant, "{\"cpu\":{\"cores\":4,\"sockets\":2,\"threads\":2}}");
    assertEquals(16, service.applyProfile(id, ownGrant, null).getCpus());

    UUID tooBig = profile(ownGrant, "{\"cpu\":{\"cores\":128,\"sockets\":2}}");
    assertThrows(
        IllegalArgumentException.class, () -> service.applyProfile(tooBig, ownGrant, null));
  }

  @Test
  void anotherGrantsProfileCannotBeUsed() {
    UUID id = profile(otherGrant, TWO_BY_FOUR);

    assertThrows(EntityNotFoundException.class, () -> service.applyProfile(id, ownGrant, null));
  }

  @Test
  void anotherTenantsProfilesAreHidden() {
    UUID id = profile(otherGrant, TWO_BY_FOUR);

    assertThrows(EntityNotFoundException.class, () -> service.getProfile(id));
    assertThrows(EntityNotFoundException.class, () -> service.deleteProfile(id));
    assertThrows(
        EntityNotFoundException.class, () -> service.updateProfile(id, new ComputeProfileUpdate()));
    assertThrows(
        AccessDeniedException.class,
        () -> service.listProfiles(1, 20, null, otherGrant, null, null));
    assertThrows(
        AccessDeniedException.class,
        () ->
            service.createProfile(
                new ComputeProfileCreate().name("x").tenantDatacenterGrantId(otherGrant)));
    verify(profiles, never()).save(any());
    verify(profiles, never()).delete(any());
  }

  @Test
  void systemProfilesCanBeReadButNotChanged() {
    UUID id = profile(null, TWO_BY_FOUR);

    assertTrue(service.getProfile(id).getIsSystem());
    assertThrows(IllegalStateException.class, () -> service.deleteProfile(id));
    assertThrows(
        IllegalStateException.class, () -> service.updateProfile(id, new ComputeProfileUpdate()));
  }

  @Test
  void listsSystemAndGrantProfilesSmallestFirst() {
    ComputeProfileEntity large =
        entity(null, "{\"cpu\":{\"cores\":4},\"memory\":{\"sizeMb\":8192}}");
    ComputeProfileEntity small =
        entity(null, "{\"cpu\":{\"cores\":1},\"memory\":{\"sizeMb\":2048}}");
    ComputeProfileEntity own = entity(ownGrant, TWO_BY_FOUR);
    when(profiles.findSystemProfiles()).thenReturn(List.of(large, small));
    when(profiles.findByTenantDatacenterGrantId(eq(ownGrant), any()))
        .thenReturn(new PageImpl<>(List.of(own)));

    assertEquals(
        List.of(small.getId(), own.getId(), large.getId()),
        service.listUsableProfiles(ownTenant, ownGrant).stream()
            .map(ComputeProfile::getId)
            .toList());
    assertEquals(2, service.listUsableProfiles(ownTenant, null).size());
    assertThrows(
        EntityNotFoundException.class, () -> service.listUsableProfiles(ownTenant, otherGrant));
  }

  private UUID profile(UUID grantId, String spec) {
    ComputeProfileEntity entity = entity(grantId, spec);
    when(profiles.findById(entity.getId())).thenReturn(Optional.of(entity));
    return entity.getId();
  }

  private static ComputeProfileEntity entity(UUID grantId, String spec) {
    ComputeProfileEntity entity = new ComputeProfileEntity();
    entity.setId(UUID.randomUUID());
    entity.setName("profile");
    entity.setTenantDatacenterGrantId(grantId);
    entity.setSystem(grantId == null);
    entity.setSpec(spec);
    return entity;
  }

  private static TenantDatacenterGrantEntity grant(UUID id, UUID tenantId) {
    TenantEntity tenant = new TenantEntity();
    tenant.setId(tenantId);
    TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
    grant.setId(id);
    grant.setTenant(tenant);
    return grant;
  }

  @Test
  void profileGivesTheCpuTypeAndDevices() {
    UUID id =
        profile(
            ownGrant,
            "{\"cpu\":{\"cores\":2},\"memory\":{\"sizeMb\":4096},\"cpuType\":\"x86-64-v3\","
                + "\"devices\":[{\"type\":\"gpu\",\"count\":2}]}");

    assertEquals("x86-64-v3", service.applyProfile(id, ownGrant, null).getCpuType());
    assertEquals(
        "v4", service.applyProfile(id, ownGrant, new ComputeSpec().cpuType("v4")).getCpuType());
    assertEquals(
        List.of(new DeviceRequest().type("gpu").count(2)), service.devicesOf(id, ownGrant));
    assertNull(service.devicesOf(profile(ownGrant, TWO_BY_FOUR), ownGrant));
    assertThrows(RuntimeException.class, () -> service.devicesOf(id, UUID.randomUUID()));
  }

  @Test
  void aProfileWithHardwareNeedsTheEnterpriseEdition() {
    ComputeProfileCreate create =
        new ComputeProfileCreate()
            .name("gpu")
            .tenantDatacenterGrantId(ownGrant)
            .spec(new Spec().cpu(new CpuSpec().cores(2)).cpuType("x86-64-v3"));
    ResponseStatusException refused =
        assertThrows(ResponseStatusException.class, () -> service.createProfile(create));
    assertEquals(422, refused.getStatusCode().value());

    service.setPlacement(
        VmPlacementsForTests.with(mock(PlacementPolicy.class), mock(PlacementStore.class), null));
    create.getSpec().getCpu().setType(CpuSpec.TypeEnum.HOST_PASSTHROUGH);
    assertThrows(IllegalArgumentException.class, () -> service.createProfile(create));
  }
}
