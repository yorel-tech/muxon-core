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

import com.yorel.muxon.api.model.NamedItem;
import com.yorel.muxon.api.model.PlacementGroup;
import com.yorel.muxon.api.model.PlacementGroupRequest;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.placement.PlacementStore.GroupView;
import com.yorel.muxon.db.placement.Strength;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.AuditService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The groups that a tenant keeps on different servers, or on one. */
@Service
@ConditionalOnMissingClass("com.yorel.muxon.ent.controllers.PlacementGroupsController")
public class PlacementGroupService {

  private final PlacementStore placements;
  private final VmPlacement access;
  private final TenantDatacenterGrantRepository grants;
  private final JdbcTemplate db;
  private final AuditService audit;
  private final IdpUserRepository users;

  PlacementGroupService(
      PlacementStore placements,
      VmPlacement access,
      TenantDatacenterGrantRepository grants,
      JdbcTemplate db,
      AuditService audit,
      IdpUserRepository users) {
    this.placements = placements;
    this.access = access;
    this.grants = grants;
    this.db = db;
    this.audit = audit;
    this.users = users;
  }

  private TenantDatacenterGrantEntity grant(UUID tenantId, UUID datacenterId) {
    return grants
        .findByTenant_IdAndDatacenter_Id(tenantId, datacenterId)
        .orElseThrow(() -> new EntityNotFoundException("Datacenter not found"));
  }

  @Transactional(readOnly = true)
  public List<PlacementGroup> list(UUID tenantId, UUID datacenterId) {
    return toApi(
        db.queryForList(
            "SELECT id FROM placement_groups WHERE tenant_datacenter_grant_id = ?",
            UUID.class,
            grant(tenantId, datacenterId).getId()));
  }

  @Transactional(readOnly = true)
  public PlacementGroup get(UUID tenantId, UUID datacenterId, UUID id) {
    return require(grant(tenantId, datacenterId).getId(), id);
  }

  private PlacementGroup require(UUID grantId, UUID id) {
    if (!placements.isGroupOf(id, grantId)) {
      throw new EntityNotFoundException("Placement group not found");
    }
    return toApi(List.of(id)).getFirst();
  }

  @Transactional
  public PlacementGroup create(UUID tenantId, UUID datacenterId, PlacementGroupRequest request) {
    TenantDatacenterGrantEntity grant = grant(tenantId, datacenterId);
    lock(grant.getId());
    access.requireNodesForGroups(grant.getId());
    requireFreeName(grant.getId(), request.getName());
    UUID id =
        placements.createGroup(
            grant.getId(),
            null,
            request.getName(),
            GroupRule.Kind.valueOf(request.getRule().getValue()),
            strength(request));
    audit("create", grant, id, request);
    return require(grant.getId(), id);
  }

  @Transactional
  public PlacementGroup update(
      UUID tenantId, UUID datacenterId, UUID id, PlacementGroupRequest request) {
    TenantDatacenterGrantEntity grant = grant(tenantId, datacenterId);
    lock(grant.getId());
    PlacementGroup before = require(grant.getId(), id);
    if (!before.getRule().getValue().equals(request.getRule().getValue())
        || !before.getStrength().getValue().equals(strength(request).name())) {
      access.requireNodesForGroups(grant.getId());
    }
    if (!before.getName().equals(request.getName())) {
      requireFreeName(grant.getId(), request.getName());
    }
    db.update(
        "UPDATE placement_groups SET name = ?, rule = ?, strength = ?, updated_at = now()"
            + " WHERE id = ?",
        request.getName(),
        request.getRule().getValue(),
        strength(request).name(),
        id);
    audit("update", grant, id, request);
    return require(grant.getId(), id);
  }

  @Transactional
  public void delete(UUID tenantId, UUID datacenterId, UUID id) {
    TenantDatacenterGrantEntity grant = grant(tenantId, datacenterId);
    lock(grant.getId());
    PlacementGroup group = require(grant.getId(), id);
    if (!group.getVms().isEmpty()) {
      throw new IllegalStateException("The placement group still has VMs. Take them out first.");
    }
    db.update("DELETE FROM placement_groups WHERE id = ?", id);
    audit("delete", grant, id, Map.of("name", group.getName()));
  }

  /** Puts a VM into the group, also when it is in another one. It stays on its server. */
  @Transactional
  public PlacementGroup join(UUID tenantId, UUID datacenterId, UUID id, UUID vmId) {
    access.requireGroupAccess(tenantId);
    TenantDatacenterGrantEntity grant = grant(tenantId, datacenterId);
    lock(grant.getId());
    require(grant.getId(), id);
    int changed =
        db.update(
            "UPDATE vms v SET placement_group_id = ?, updated_at = now()"
                + " WHERE v.id = ? AND v.tenant_datacenter_grant_id = ? AND"
                + PlacementStore.EXISTS,
            id,
            vmId,
            grant.getId());
    if (changed == 0) {
      throw new EntityNotFoundException("VM not found");
    }
    // Whoever asks why the rule is broken now should find this.
    db.update("UPDATE placement_groups SET updated_at = now() WHERE id = ?", id);
    audit("join", grant, vmId, Map.of("groupId", id));
    return require(grant.getId(), id);
  }

  @Transactional
  public PlacementGroup leave(UUID tenantId, UUID datacenterId, UUID id, UUID vmId) {
    access.requireGroupAccess(tenantId);
    TenantDatacenterGrantEntity grant = grant(tenantId, datacenterId);
    lock(grant.getId());
    require(grant.getId(), id);
    int changed =
        db.update(
            "UPDATE vms SET placement_group_id = NULL, updated_at = now()"
                + " WHERE id = ? AND placement_group_id = ?",
            vmId,
            id);
    if (changed == 0) {
      throw new EntityNotFoundException("The VM is not in this placement group");
    }
    audit("leave", grant, vmId, Map.of("groupId", id));
    return require(grant.getId(), id);
  }

  /** Creating a VM of the grant takes the same lock. */
  private void lock(UUID grantId) {
    db.queryForList(
        "SELECT id FROM tenant_datacenter_grants WHERE id = ? FOR NO KEY UPDATE", grantId);
  }

  private void requireFreeName(UUID grantId, String name) {
    if (placements.hasGroupNamed(grantId, name)) {
      throw new IllegalStateException("There is a placement group with this name already");
    }
  }

  private void audit(String what, TenantDatacenterGrantEntity grant, UUID id, Object data) {
    UserPrincipal caller = VmPlacement.caller();
    IdpUserEntity user =
        caller == null
            ? null
            : users.findByExternalId(caller.id()).stream().findFirst().orElse(null);
    audit.logAction("placement_group:" + what, user, grant.getTenant(), id, data);
  }

  private static Strength strength(PlacementGroupRequest request) {
    return request.getStrength() == null
        ? Strength.PREFERRED
        : Strength.valueOf(request.getStrength().getValue());
  }

  private List<PlacementGroup> toApi(List<UUID> ids) {
    List<GroupView> groups = placements.groups(ids);
    Map<UUID, String> names = new HashMap<>();
    db.query(
        "SELECT id, name FROM vms WHERE placement_group_id = ANY (?)"
            + " UNION ALL SELECT id, name FROM stack WHERE id = ANY (?)",
        row -> {
          names.put(row.getObject(1, UUID.class), row.getString(2));
        },
        ids.toArray(UUID[]::new),
        groups.stream().map(GroupView::stackId).filter(Objects::nonNull).toArray(UUID[]::new));
    return groups.stream()
        .map(
            group ->
                new PlacementGroup()
                    .id(group.rule().id())
                    .name(group.rule().name())
                    .rule(PlacementGroup.RuleEnum.fromValue(group.rule().kind().name()))
                    .strength(PlacementGroup.StrengthEnum.fromValue(group.rule().strength().name()))
                    .state(PlacementGroup.StateEnum.fromValue(group.state().name()))
                    .stack(group.stackId() == null ? null : item(group.stackId(), names))
                    .vms(group.nodeByVm().keySet().stream().map(vm -> item(vm, names)).toList()))
        .toList();
  }

  private static NamedItem item(UUID id, Map<UUID, String> names) {
    return new NamedItem().id(id).name(names.get(id));
  }
}
