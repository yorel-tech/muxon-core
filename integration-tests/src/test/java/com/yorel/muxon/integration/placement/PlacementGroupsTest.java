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
package com.yorel.muxon.integration.placement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.PlacementGroup;
import com.yorel.muxon.api.model.PlacementGroupRequest;
import com.yorel.muxon.api.model.PlacementGroupRequest.RuleEnum;
import com.yorel.muxon.api.model.PlacementGroupRequest.StrengthEnum;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.info.InfoService;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.TenantDatacenterGrantService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.placement.PlacementGroupService;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/** Placement groups in Core, without the enterprise edition, on the real database. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class PlacementGroupsTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private PlacementGroupService groups;
  @Autowired private VmsService vms;
  @Autowired private TenantDatacenterGrantService grants;
  @Autowired private InfoService info;
  @Autowired private TransactionTemplate transactions;

  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub orchestrator;
  @MockitoBean private AuthorizationService authorization;

  private final UUID providerId = UUID.randomUUID();
  private final UUID clusterId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    db.update(
        "INSERT INTO providers (id, name, type, endpoint)"
            + " VALUES (?, ?, 'PROXMOX', 'https://pve:8006')",
        providerId,
        "provider-" + providerId);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'cluster')",
        clusterId,
        providerId);
    for (String name : List.of("pve1", "pve2", "pve3")) {
      db.update(
          "INSERT INTO nodes (cluster_id, provider_id, name, external_id, status)"
              + " VALUES (?, ?, ?, ?, 'READY')",
          clusterId,
          providerId,
          name,
          name);
    }
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    tenant(tenantId, grantId);

    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal("u", "u", List.of()), null));
    when(authorization.isAllowedForTenant(any(), any(), any())).thenReturn(true);
    when(orchestrator.createVM(any()))
        .thenAnswer(
            call ->
                JobResponse.newBuilder()
                    .setJobId(UUID.randomUUID().toString())
                    .setJobType("VM_CREATE")
                    .setStatus("PENDING")
                    .setEntityType("VM")
                    .build());
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  private void tenant(UUID id, UUID grant) {
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, "tenant-" + id);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        grant,
        id,
        datacenterId);
  }

  private static PlacementGroupRequest group(String name, RuleEnum rule) {
    return new PlacementGroupRequest().name(name).rule(rule).strength(StrengthEnum.REQUIRED);
  }

  private PlacementGroup create(String name, RuleEnum rule) {
    return groups.create(tenantId, datacenterId, group(name, rule));
  }

  /** Creates a VM and says where it ended up, as the orchestrator would. */
  private UUID vm(String name, UUID groupId, String node) {
    UUID id =
        vms.createVm(
                tenantId,
                new VmCreateRequest()
                    .name(name)
                    .tenantDatacenterGrantId(grantId)
                    .placementGroupId(groupId)
                    .spec(new VmSpec().compute(new ComputeSpec().cpus(1).memorySizeMb(512))))
            .getId();
    db.update(
        "UPDATE vms SET status = 'ACTIVE', node_id ="
            + " (SELECT id FROM nodes WHERE provider_id = ? AND name = ?) WHERE id = ?",
        providerId,
        node,
        id);
    return id;
  }

  /** What the console reads. A request has one session, as here. */
  private boolean groupsAvailable() {
    return transactions.execute(
        status ->
            grants.getTenantDatacenterGrant(tenantId, datacenterId).getPlacementGroupsAvailable());
  }

  private PlacementGroup read(PlacementGroup group) {
    return groups.get(tenantId, datacenterId, group.getId());
  }

  @Test
  void coreSaysThatItHasGroupsButNoOtherPlacementRules() {
    List<String> capabilities = info.getInfo().getCapabilities();
    assertTrue(capabilities.contains("compute.placement_groups"), capabilities.toString());
    assertTrue(!capabilities.contains("compute.placement"), capabilities.toString());
  }

  @Test
  void vmsStayApart() {
    PlacementGroup db = create("db", RuleEnum.APART);
    assertEquals(PlacementGroup.StrengthEnum.REQUIRED, db.getStrength());
    vm("db-1", db.getId(), "pve1");
    vm("db-2", db.getId(), "pve2");
    UUID third = vm("db-3", db.getId(), "pve3");

    assertEquals(
        List.of("db-1", "db-2", "db-3"),
        read(db).getVms().stream().map(vm -> vm.getName()).sorted().toList());
    assertEquals(PlacementGroup.StateEnum.MET, read(db).getState());
    assertThrows(NoNodeFitsException.class, () -> vm("db-4", db.getId(), "pve1"));

    // Somebody moves one of them outside Muxon.
    this.db.update(
        "UPDATE vms SET node_id = (SELECT id FROM nodes WHERE provider_id = ? AND name = 'pve1')"
            + " WHERE id = ?",
        providerId,
        third);
    assertEquals(PlacementGroup.StateEnum.NOT_MET, read(db).getState());
  }

  @Test
  void vmsStayTogether() {
    PlacementGroup shop = create("shop", RuleEnum.TOGETHER);
    vm("web", shop.getId(), "pve2");
    UUID cache = vm("cache", null, "pve3");

    groups.join(tenantId, datacenterId, shop.getId(), cache);
    assertEquals(PlacementGroup.StateEnum.NOT_MET, read(shop).getState());
    assertThrows(
        IllegalStateException.class, () -> groups.delete(tenantId, datacenterId, shop.getId()));

    groups.leave(tenantId, datacenterId, shop.getId(), cache);
    assertEquals(PlacementGroup.StateEnum.MET, read(shop).getState());
    assertNull(
        db.queryForObject("SELECT placement_group_id FROM vms WHERE id = ?", UUID.class, cache));
  }

  @Test
  void aTenantNeitherSeesNorUsesTheGroupsOfAnother() {
    PlacementGroup group = create("db", RuleEnum.APART);
    UUID vm = vm("db-1", group.getId(), "pve1");
    UUID other = UUID.randomUUID();
    tenant(other, UUID.randomUUID());

    assertEquals(List.of(), groups.list(other, datacenterId));
    assertThrows(
        EntityNotFoundException.class, () -> groups.get(other, datacenterId, group.getId()));
    assertThrows(
        EntityNotFoundException.class, () -> groups.delete(other, datacenterId, group.getId()));
    // The same name is free for the other tenant, but its group does not take the VM.
    PlacementGroup theirs = groups.create(other, datacenterId, group("db", RuleEnum.APART));
    assertThrows(
        EntityNotFoundException.class, () -> groups.join(other, datacenterId, theirs.getId(), vm));
    assertEquals(
        List.of(group.getId()),
        groups.list(tenantId, datacenterId).stream().map(PlacementGroup::getId).toList());
    assertThrows(IllegalStateException.class, () -> create("db", RuleEnum.TOGETHER));
  }

  @Test
  void aServerThatIsDownStillCounts() {
    db.update(
        "UPDATE nodes SET status = 'DOWN' WHERE provider_id = ? AND name = 'pve3'", providerId);
    create("db", RuleEnum.APART);
  }

  @Test
  void aClusterThatShrinksKeepsItsGroupsButGetsNoNewOnes() {
    PlacementGroup group = create("db", RuleEnum.APART);
    assertEquals(true, groupsAvailable());
    db.update("DELETE FROM nodes WHERE provider_id = ? AND name = 'pve3'", providerId);

    assertEquals(false, groupsAvailable());
    assertThrows(TooFewNodesForGroupsException.class, () -> create("web", RuleEnum.APART));
    assertThrows(
        TooFewNodesForGroupsException.class,
        () -> groups.update(tenantId, datacenterId, group.getId(), group("db", RuleEnum.TOGETHER)));
    groups.update(tenantId, datacenterId, group.getId(), group("data", RuleEnum.APART));
    vm("data-1", group.getId(), "pve1");
    assertEquals("data", read(group).getName());
    assertEquals(1, read(group).getVms().size());
  }
}
