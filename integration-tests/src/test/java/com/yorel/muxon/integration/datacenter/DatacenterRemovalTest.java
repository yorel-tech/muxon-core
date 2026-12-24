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
package com.yorel.muxon.integration.datacenter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.DatacentersService;
import com.yorel.muxon.services.ProvidersService;
import com.yorel.muxon.services.TenantDatacenterGrantService;
import com.yorel.muxon.services.TenantsService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Access, datacenters, providers and tenants can be deleted once their VMs are deleted. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class DatacenterRemovalTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private TenantDatacenterGrantService grantService;
  @Autowired private DatacentersService datacentersService;
  @Autowired private ProvidersService providersService;
  @Autowired private TenantsService tenantsService;

  private final UUID providerId = UUID.randomUUID();
  private final UUID clusterId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final String datacenter = "dc-" + datacenterId;
  private final String tenant = "tenant-" + tenantId;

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
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        datacenter,
        clusterId);
    tenant(tenantId, tenant);
    grant(grantId, tenantId);
  }

  @Test
  void everythingCanBeDeletedAfterTheVms() {
    vm(grantId, "web", "DELETED");
    vm(grantId, "db", "DELETED");

    grantService.deleteTenantDatacenterGrant(tenantId, datacenterId);
    assertEquals(0, count("tenant_datacenter_grants", "id", grantId));
    assertEquals(0, count("vms", "tenant_datacenter_grant_id", grantId));

    datacentersService.deleteDatacenter(datacenterId);
    providersService.deleteProvider(providerId);
    assertEquals(0, count("providers", "id", providerId));
  }

  @Test
  void accessStaysWhileAVmIsNotDeleted() {
    vm(grantId, "old", "DELETED");
    vm(grantId, "web", "STOPPED");
    vm(grantId, "broken", "ERROR");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> grantService.deleteTenantDatacenterGrant(tenantId, datacenterId));

    assertEquals(
        "Tenant "
            + tenant
            + " still has VMs in datacenter "
            + datacenter
            + ": broken, web. Delete them first.",
        refused.getMessage());
    assertEquals(3, count("vms", "tenant_datacenter_grant_id", grantId));
  }

  @Test
  void deletedStackAndItsAddressesGoWithTheAccess() {
    UUID vmId = vm(grantId, "node", "DELETED");
    UUID stackId = stack("DELETING");
    db.update("UPDATE vms SET stack_id = ? WHERE id = ?", stackId, vmId);
    UUID subnetId = subnet();
    db.update(
        "INSERT INTO ipam_prefix_delegation (subnet_id, stack_id, node_vm_id, delegated_cidr)"
            + " VALUES (?, ?, ?, '10.0.0.64/28')",
        subnetId,
        stackId,
        vmId);

    grantService.deleteTenantDatacenterGrant(tenantId, datacenterId);

    assertEquals(0, count("stack", "id", stackId));
    assertEquals(0, count("ipam_prefix_delegation", "subnet_id", subnetId));
    assertEquals(1, count("subnet", "id", subnetId));
  }

  @Test
  void accessStaysWhileAStackIsNotDeleted() {
    stack("ACTIVE");
    assertThrows(
        IllegalStateException.class,
        () -> grantService.deleteTenantDatacenterGrant(tenantId, datacenterId));
    assertEquals(1, count("tenant_datacenter_grants", "id", grantId));
  }

  @Test
  void deletingADatacenterRemovesTheAccessOfEveryTenantOrOfNone() {
    UUID otherTenantId = UUID.randomUUID();
    UUID otherGrantId = UUID.randomUUID();
    tenant(otherTenantId, "tenant-" + otherTenantId);
    grant(otherGrantId, otherTenantId);
    vm(grantId, "old", "DELETED");
    UUID running = vm(otherGrantId, "web", "ACTIVE");

    assertThrows(
        IllegalStateException.class, () -> datacentersService.deleteDatacenter(datacenterId));
    assertEquals(2, count("tenant_datacenter_grants", "datacenter_id", datacenterId));
    assertEquals(1, count("vms", "tenant_datacenter_grant_id", grantId));

    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", running);
    datacentersService.deleteDatacenter(datacenterId);
    assertEquals(0, count("datacenters", "id", datacenterId));
    assertEquals(0, count("tenant_datacenter_grants", "datacenter_id", datacenterId));
  }

  @Test
  void aDatacenterWithASubnetIsNotDeleted() {
    subnet();
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> datacentersService.deleteDatacenter(datacenterId));
    assertEquals(
        "Datacenter " + datacenter + " still has subnets. Delete them first.",
        refused.getMessage());
    assertEquals(1, count("tenant_datacenter_grants", "id", grantId));
  }

  @Test
  void aProviderIsDeletedOnlyAfterItsDatacenters() {
    db.update(
        "INSERT INTO fabric_network (node_cluster_id, name, type, role)"
            + " VALUES (?, 'fabric', 'VLAN', 'TENANT_OVERLAY')",
        clusterId);

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> providersService.deleteProvider(providerId));
    assertEquals(
        "Provider provider-"
            + providerId
            + " is still used by datacenters: "
            + datacenter
            + ". Delete them first.",
        refused.getMessage());

    datacentersService.deleteDatacenter(datacenterId);
    providersService.deleteProvider(providerId);
    assertEquals(0, count("fabric_network", "node_cluster_id", clusterId));
  }

  @Test
  void aTenantCanBeDeletedAfterItsVms() {
    UUID vmId = vm(grantId, "web", "ACTIVE");
    assertThrows(IllegalStateException.class, () -> tenantsService.deleteTenant(tenantId));

    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", vmId);
    tenantsService.deleteTenant(tenantId);
    assertEquals(0, count("tenants", "id", tenantId));
  }

  private void tenant(UUID id, String name) {
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, name);
  }

  private void grant(UUID id, UUID tenantId) {
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        id,
        tenantId,
        datacenterId);
  }

  private UUID vm(UUID grantId, String name, String status) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status)"
            + " VALUES (?, ?, ?, '{}', CAST(? AS vm_status))",
        id,
        grantId,
        name,
        status);
    return id;
  }

  private UUID stack(String status) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO stack (id, tenant_datacenter_grant_id, name, status)"
            + " VALUES (?, ?, 'stack', CAST(? AS stack_status))",
        id,
        grantId,
        status);
    return id;
  }

  private UUID subnet() {
    UUID vpcId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vpc (id, tenant_id, name, cidr) VALUES (?, ?, 'vpc', '10.0.0.0/16')",
        vpcId,
        tenantId);
    db.update(
        "INSERT INTO subnet (id, vpc_id, datacenter_id, name, cidr)"
            + " VALUES (?, ?, ?, 'subnet', '10.0.0.0/24')",
        id,
        vpcId,
        datacenterId);
    return id;
  }

  private int count(String table, String column, UUID id) {
    return db.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, id);
  }
}
