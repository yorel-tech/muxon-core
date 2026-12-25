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
package com.yorel.muxon.integration.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.Vm;
import com.yorel.muxon.api.model.VmListResponse;
import com.yorel.muxon.controllers.StacksController;
import com.yorel.muxon.db.model.StackEntity;
import com.yorel.muxon.db.model.VpcEntity;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.StackService;
import com.yorel.muxon.services.TenantsService;
import com.yorel.muxon.services.VpcService;
import jakarta.persistence.EntityNotFoundException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;

/** Deleting VPCs and stacks removes them, and a stack lists its VMs. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VpcAndStackRemovalTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private VpcService vpcService;
  @Autowired private StackService stackService;
  @Autowired private StacksController stacksController;
  @Autowired private TenantsService tenantsService;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    UUID providerId = UUID.randomUUID();
    UUID clusterId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint)"
            + " VALUES (?, ?, 'PROXMOX', 'https://pve:8006')",
        providerId,
        "provider-" + providerId);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'cluster')",
        clusterId,
        providerId);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenantId, "tenant-" + tenantId);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        grantId,
        tenantId,
        datacenterId);
  }

  @Test
  void aDeletedVpcFreesItsNameAndItsPlaceInTheLimit() {
    db.update("INSERT INTO tenant_network_policy (tenant_id, max_vpcs) VALUES (?, 1)", tenantId);
    VpcEntity vpc = createVpc();
    db.update("INSERT INTO internet_gateway (vpc_id, name) VALUES (?, 'internet')", vpc.getId());
    assertThrows(IllegalStateException.class, this::createVpc);

    vpcService.delete(vpc.getId());

    assertEquals(List.of(), vpcService.listByTenant(tenantId));
    assertEquals(0, count("route_table", "vpc_id", vpc.getId()));
    assertEquals(0, count("internet_gateway", "vpc_id", vpc.getId()));
    createVpc();
  }

  @Test
  void aVpcWithASubnetStays() {
    VpcEntity vpc = createVpc();
    subnet(vpc.getId());
    assertThrows(IllegalStateException.class, () -> vpcService.delete(vpc.getId()));
    assertEquals(1, count("vpc", "id", vpc.getId()));
  }

  @Test
  void aTenantCanBeDeletedAfterItsVpcsAndStacks() {
    VpcEntity vpc = createVpc();
    StackEntity stack = createStack();
    vpcService.delete(vpc.getId());
    stackService.delete(stack.getId());

    tenantsService.deleteTenant(tenantId);
    assertEquals(0, count("tenants", "id", tenantId));
  }

  @Test
  void aDeletedStackFreesItsNameAndTakesItsRightsWithIt() {
    StackEntity stack = createStack();
    UUID deletedVm = vm("old", "DELETED", stack.getId());
    UUID subnetId = subnet(createVpc().getId());
    delegation(subnetId, stack.getId(), deletedVm);
    allowOnSubnet(subnetId, "STACK", stack.getId());
    allowOnSubnet(subnetId, "ROLE", tenantId);

    stackService.delete(stack.getId());

    assertEquals(List.of(), stackService.listByGrant(tenantId, datacenterId));
    assertEquals(1, count("vms", "id", deletedVm));
    assertEquals(0, count("ipam_prefix_delegation", "subnet_id", subnetId));
    assertEquals(0, count("subnet_rbac", "principal_id", stack.getId()));
    assertEquals(1, count("subnet_rbac", "principal_id", tenantId));
    createStack();
  }

  @Test
  void aStackWithAVmStays() {
    StackEntity stack = createStack();
    vm("web", "STOPPED", stack.getId());
    assertThrows(IllegalStateException.class, () -> stackService.delete(stack.getId()));
    assertEquals(1, count("stack", "id", stack.getId()));
  }

  @Test
  void aStackListsItsVmsButNotDeletedOnesOrOthers() {
    UUID stackId = createStack().getId();
    vm("web-1", "ACTIVE", stackId);
    vm("web-2", "STOPPED", stackId);
    vm("old", "DELETED", stackId);
    vm("elsewhere", "ACTIVE", null);

    VmListResponse all = listVms(tenantId, stackId, 1, 20);
    assertEquals(
        List.of("web-1", "web-2"), all.getItems().stream().map(Vm::getName).sorted().toList());
    assertEquals(2, all.getTotal());

    VmListResponse secondPage = listVms(tenantId, stackId, 2, 1);
    assertEquals(1, secondPage.getItems().size());
    assertEquals(2, secondPage.getTotal());

    assertThrows(EntityNotFoundException.class, () -> listVms(UUID.randomUUID(), stackId, 1, 20));
  }

  @Test
  void theMigrationRemovesWhatEarlierVersionsLeftBehind() {
    UUID gone = createVpc().getId();
    UUID inUse = vpcService.create(tenantId, "in-use", "10.1.0.0/16", null, null).getId();
    UUID active = vpcService.create(tenantId, "active", "10.2.0.0/16", null, null).getId();
    UUID subnetId = subnet(inUse);
    db.update("UPDATE vpc SET status = 'DELETING' WHERE id IN (?, ?)", gone, inUse);
    UUID stackId = createStack().getId();
    delegation(subnetId, stackId, vm("old", "DELETED", stackId));
    allowOnSubnet(subnetId, "STACK", stackId);
    db.update("UPDATE stack SET status = 'DELETING' WHERE id = ?", stackId);

    new ResourceDatabasePopulator(
            new ClassPathResource(
                "db/migration/oss/V202612250510__remove_deleted_vpcs_and_stacks.sql"))
        .execute(db.getDataSource());

    assertEquals(0, count("vpc", "id", gone));
    assertEquals(1, count("vpc", "id", active));
    assertEquals(
        "ACTIVE",
        db.queryForObject("SELECT status::text FROM vpc WHERE id = ?", String.class, inUse));
    assertEquals(0, count("stack", "id", stackId));
    assertEquals(0, count("subnet_rbac", "principal_id", stackId));
  }

  private VpcEntity createVpc() {
    return vpcService.create(tenantId, "production", "10.0.0.0/16", null, null);
  }

  private StackEntity createStack() {
    return stackService.create(tenantId, datacenterId, "shop", null, null, null);
  }

  private VmListResponse listVms(UUID tenantId, UUID stackId, int page, int perPage) {
    return stacksController.listStackVms(tenantId, datacenterId, stackId, page, perPage).getBody();
  }

  private UUID vm(String name, String status, UUID stackId) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, stack_id)"
            + " VALUES (?, ?, ?, '{}', CAST(? AS vm_status), ?)",
        id,
        grantId,
        name,
        status,
        stackId);
    return id;
  }

  private UUID subnet(UUID vpcId) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO subnet (id, vpc_id, datacenter_id, name, cidr)"
            + " VALUES (?, ?, ?, 'subnet', '10.0.0.0/24')",
        id,
        vpcId,
        datacenterId);
    return id;
  }

  private void delegation(UUID subnetId, UUID stackId, UUID vmId) {
    db.update(
        "INSERT INTO ipam_prefix_delegation (subnet_id, stack_id, node_vm_id, delegated_cidr)"
            + " VALUES (?, ?, ?, '10.0.0.64/28')",
        subnetId,
        stackId,
        vmId);
  }

  private void allowOnSubnet(UUID subnetId, String type, UUID principalId) {
    db.update(
        "INSERT INTO subnet_rbac (subnet_id, principal_type, principal_id, permissions)"
            + " VALUES (?, CAST(? AS subnet_principal_type), ?, '{ATTACH,VIEW}')",
        subnetId,
        type,
        principalId);
  }

  private int count(String table, String column, UUID id) {
    return db.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, id);
  }
}
