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
package com.yorel.muxon.services.placement;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.PlacementGroupRequest;
import com.yorel.muxon.api.model.PlacementGroupRequest.RuleEnum;
import com.yorel.muxon.api.model.PlacementGroupRequest.StrengthEnum;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.GroupView;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** The SQL runs in the integration tests. */
class PlacementGroupServiceTest {

  private final UUID tenantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID groupId = UUID.randomUUID();
  private final PlacementStore store = mock(PlacementStore.class);
  private final VmPlacement access = mock(VmPlacement.class);
  private final TenantDatacenterGrantRepository grants =
      mock(TenantDatacenterGrantRepository.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final AuditService audit = mock(AuditService.class);
  private final TenantDatacenterGrantEntity grant = new TenantDatacenterGrantEntity();
  private final PlacementGroupService service =
      new PlacementGroupService(store, access, grants, db, audit, mock(IdpUserRepository.class));

  @BeforeEach
  void setUp() {
    grant.setId(UUID.randomUUID());
    when(grants.findByTenant_IdAndDatacenter_Id(tenantId, datacenterId))
        .thenReturn(Optional.of(grant));
    when(store.isGroupOf(groupId, grant.getId())).thenReturn(true);
    when(store.createGroup(any(), any(), any(), any(), any())).thenReturn(groupId);
    group(Map.of());
  }

  private void group(Map<UUID, UUID> nodeByVm) {
    when(store.groups(List.of(groupId)))
        .thenReturn(
            List.of(
                new GroupView(
                    new GroupRule(groupId, "db", GroupRule.Kind.APART, Strength.PREFERRED),
                    null,
                    nodeByVm)));
  }

  private void tooFewServers() {
    doThrow(new TooFewNodesForGroupsException()).when(access).requireNodesForGroups(grant.getId());
  }

  private static PlacementGroupRequest request(String name) {
    return new PlacementGroupRequest().name(name).rule(RuleEnum.APART);
  }

  @Test
  void aNewGroupIsAPreferenceUnlessItSaysMore() {
    service.create(tenantId, datacenterId, request("db"));
    verify(store).createGroup(grant.getId(), null, "db", GroupRule.Kind.APART, Strength.PREFERRED);

    service.create(
        tenantId,
        datacenterId,
        request("near").rule(RuleEnum.TOGETHER).strength(StrengthEnum.REQUIRED));
    verify(store)
        .createGroup(grant.getId(), null, "near", GroupRule.Kind.TOGETHER, Strength.REQUIRED);
  }

  @Test
  void aNewGroupNeedsEnoughServersAndAFreeName() {
    when(store.hasGroupNamed(grant.getId(), "taken")).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () -> service.create(tenantId, datacenterId, request("taken")));
    tooFewServers();
    assertThrows(
        TooFewNodesForGroupsException.class,
        () -> service.create(tenantId, datacenterId, request("db")));

    verify(store, never()).createGroup(any(), any(), any(), any(), any());
  }

  @Test
  void withTooFewServersAGroupCanBeRenamedButItsRuleStays() {
    tooFewServers();

    assertDoesNotThrow(() -> service.update(tenantId, datacenterId, groupId, request("other")));
    assertThrows(
        TooFewNodesForGroupsException.class,
        () ->
            service.update(tenantId, datacenterId, groupId, request("db").rule(RuleEnum.TOGETHER)));
    assertThrows(
        TooFewNodesForGroupsException.class,
        () ->
            service.update(
                tenantId, datacenterId, groupId, request("db").strength(StrengthEnum.REQUIRED)));
  }

  @Test
  void onlyAnEmptyGroupIsDeleted() {
    tooFewServers();
    group(Map.of(UUID.randomUUID(), UUID.randomUUID()));
    assertThrows(
        IllegalStateException.class, () -> service.delete(tenantId, datacenterId, groupId));
    verify(db, never()).update(contains("DELETE"), eq(groupId));

    group(Map.of());
    service.delete(tenantId, datacenterId, groupId);
    verify(db).update(contains("DELETE"), eq(groupId));
  }

  @Test
  void joiningNeedsAccessToGroupsAndAVmOfTheGrant() {
    UUID vmId = UUID.randomUUID();
    assertThrows(
        EntityNotFoundException.class, () -> service.join(tenantId, datacenterId, groupId, vmId));
    assertThrows(
        EntityNotFoundException.class, () -> service.leave(tenantId, datacenterId, groupId, vmId));

    doThrow(new PermissionDeniedException("no")).when(access).requireGroupAccess(tenantId);
    assertThrows(
        PermissionDeniedException.class, () -> service.join(tenantId, datacenterId, groupId, vmId));
    assertThrows(
        PermissionDeniedException.class,
        () -> service.leave(tenantId, datacenterId, groupId, vmId));
  }

  @Test
  void groupsOfOthersAreNotFound() {
    assertThrows(
        EntityNotFoundException.class,
        () -> service.get(tenantId, datacenterId, UUID.randomUUID()));
    assertThrows(
        EntityNotFoundException.class, () -> service.get(UUID.randomUUID(), datacenterId, groupId));
  }
}
