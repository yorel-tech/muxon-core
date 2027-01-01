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
package com.yorel.muxon.integration.blueprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.Blueprint;
import com.yorel.muxon.api.model.BlueprintDeployRequest;
import com.yorel.muxon.api.model.BlueprintDeployment;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.SubnetService;
import com.yorel.muxon.services.blueprint.BlueprintDeployService;
import com.yorel.muxon.services.blueprint.BlueprintService;
import com.yorel.muxon.services.blueprint.BlueprintSource;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Blueprints against the real database. Only the orchestrator and the role check are replaced. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class BlueprintDeploymentTest extends StorageIntegrationTestBase {

  private static final String YAML =
      """
      formatVersion: 1
      inputs:
        servers: {type: integer, default: 2}
        network: {type: subnet, default: app}
        password: {type: string, secret: true}
      resources:
        web:
          type: vm
          count: ${input.servers}
          profile: Small
          disks: [{sizeGb: 10}]
          networks: [{subnet: "${input.network}"}]
          customization:
            osFamily: linux
            linux: {users: [{name: admin, password: "${input.password}"}]}
        db:
          type: vm
          cpus: 4
          memoryMb: 4096
          disks: [{sizeGb: 20}, {sizeGb: 100}]
      """;

  @Autowired private JdbcTemplate db;
  @Autowired private BlueprintService blueprints;
  @Autowired private BlueprintDeployService deployments;
  @Autowired private SubnetService subnetService;

  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub orchestrator;
  @MockitoBean private AuthorizationService authorization;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID vpcId = UUID.randomUUID();
  private final UUID subnetId = UUID.randomUUID();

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
    db.update(
        "INSERT INTO vpc (id, tenant_id, name, cidr) VALUES (?, ?, 'main', '10.0.0.0/16')",
        vpcId,
        tenantId);
    db.update(
        "INSERT INTO subnet (id, vpc_id, datacenter_id, name, cidr)"
            + " VALUES (?, ?, ?, 'app', '10.0.0.0/24')",
        subnetId,
        vpcId,
        datacenterId);
    // What SubnetService adds to every new subnet.
    db.update(
        "INSERT INTO subnet_rbac (subnet_id, principal_type, principal_id, permissions)"
            + " VALUES (?, 'ROLE', ?, '{ATTACH,VIEW}')",
        subnetId,
        tenantId);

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

  private Blueprint blueprint(String name) {
    return blueprints.create(tenantId, new BlueprintWrite().name(name).definition(YAML));
  }

  private BlueprintDeployment deploy(Blueprint blueprint, String stack, Map<String, Object> more) {
    Map<String, Object> inputs = new java.util.HashMap<>(Map.of("password", "s3cret-value"));
    inputs.putAll(more);
    return deployments.deploy(
        tenantId,
        blueprint.getId(),
        new BlueprintDeployRequest()
            .tenantDatacenterGrantId(grantId)
            .stackName(stack)
            .inputs(inputs));
  }

  @Test
  void savesTheStackAndItsVmsAndStartsThem() {
    Blueprint blueprint = blueprint("shop");

    BlueprintDeployment deployment = deploy(blueprint, "shop", Map.of());

    // Only Enterprise has rules that hold a deployment for approval.
    assertNull(deployment.getApproval());
    assertEquals(
        List.of("shop-db", "shop-web-1", "shop-web-2"),
        db.queryForList(
            "SELECT name FROM vms WHERE stack_id = ? AND status = 'PENDING' ORDER BY name",
            String.class,
            deployment.getStackId()));
    assertEquals(
        blueprint.getId(),
        db.queryForObject(
            "SELECT blueprint_id FROM stack WHERE id = ?", UUID.class, deployment.getStackId()));
    assertEquals(
        2,
        count(
            "SELECT count(*) FROM vms WHERE stack_id = ? AND subnet_id = ?",
            deployment.getStackId(),
            subnetId));
    assertEquals(
        0,
        count(
            "SELECT count(*) FROM vms WHERE stack_id = ? AND customization::text LIKE ?",
            deployment.getStackId(),
            "%s3cret-value%"));
    verify(orchestrator, Mockito.times(3)).createVM(any());
  }

  @Test
  void aPreviewNamesTheVmsAsTheDeploymentWouldAndSavesNothing() {
    assertEquals(
        List.of("shop-web-1", "shop-web-2", "shop-db"),
        deployments
            .previewChanges(tenantId, blueprint("shop").getId(), grantId, "shop", Map.of())
            .stream()
            .map(change -> change.name())
            .toList());
    assertNothingSaved();
  }

  @Test
  void aStackDeployedWithAnExpiryDateHasTheOnlyLease() {
    OffsetDateTime end = OffsetDateTime.now(ZoneOffset.UTC).plusDays(5).withNano(0);
    BlueprintDeployment deployment =
        deployments.deploy(
            tenantId,
            blueprint("shop").getId(),
            new BlueprintDeployRequest()
                .tenantDatacenterGrantId(grantId)
                .stackName("shop")
                .expiresAt(end)
                .inputs(Map.of("password", "s3cret-value")));

    assertEquals(
        1,
        count(
            "SELECT count(*) FROM leases WHERE stack_id = ? AND expires_at = ?",
            deployment.getStackId(),
            end));
    assertEquals(
        0,
        count(
            "SELECT count(*) FROM leases WHERE vm_id IN (SELECT id FROM vms WHERE stack_id = ?)",
            deployment.getStackId()));
  }

  @Test
  void savesNothingWhenTheVmsTogetherExceedALimit() {
    // The VMs use 2 x 1 and 4 CPUs or more, and each of them fits on its own.
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"maxCpus\": 5}'::jsonb WHERE id = ?",
        grantId);
    Blueprint blueprint = blueprint("shop");

    QuotaExceededException refused =
        assertThrows(QuotaExceededException.class, () -> deploy(blueprint, "shop", Map.of()));

    assertTrue(refused.getViolations().get("maxCpus").contains("0 of 5 in use"));
    assertNothingSaved();
  }

  @Test
  void aPublishedDefinitionIsDeployedWithWhatItsEditionRecords() {
    List<UUID> recorded = new java.util.ArrayList<>();
    BlueprintDeployRequest request =
        new BlueprintDeployRequest()
            .tenantDatacenterGrantId(grantId)
            .stackName("shop")
            .inputs(Map.of("password", "s3cret-value"));

    assertThrows(
        IllegalStateException.class,
        () ->
            deployments.deploy(
                tenantId,
                new BlueprintSource(
                    UUID.randomUUID(),
                    YAML,
                    Map.of(),
                    request,
                    (stackId, vmIds) -> {
                      throw new IllegalStateException("not recorded");
                    }),
                request));
    assertNothingSaved();

    BlueprintDeployment deployment =
        deployments.deploy(
            tenantId,
            new BlueprintSource(
                UUID.randomUUID(),
                YAML,
                Map.of(),
                request,
                (stackId, vmIds) -> {
                  // In the same transaction, so the rows are there to point to.
                  assertEquals(1, count("SELECT count(*) FROM stack WHERE id = ?", stackId));
                  assertEquals(3, count("SELECT count(*) FROM vms WHERE stack_id = ?", stackId));
                  recorded.addAll(vmIds);
                }),
            request);

    assertEquals(3, recorded.size());
    assertEquals(3, count("SELECT count(*) FROM vms WHERE stack_id = ?", deployment.getStackId()));
    assertNull(
        db.queryForObject(
            "SELECT blueprint_id FROM stack WHERE id = ?", UUID.class, deployment.getStackId()));
  }

  @Test
  void savesNothingWithoutAccessToTheSubnet() {
    db.update("DELETE FROM subnet_rbac WHERE subnet_id = ?", subnetId);
    Blueprint blueprint = blueprint("shop");

    assertThrows(PermissionDeniedException.class, () -> deploy(blueprint, "shop", Map.of()));

    assertNothingSaved();
  }

  @Test
  void placementGroupsNeedThreeServers() {
    Blueprint blueprint =
        blueprints.create(
            tenantId,
            new BlueprintWrite()
                .name("db")
                .definition(
                    """
                    formatVersion: 1
                    placementGroups: {db: {rule: apart, required: true}}
                    resources:
                      db: {type: vm, count: 2, cpus: 1, memoryMb: 512, disks: [{sizeGb: 1}],
                           placementGroup: db}
                    """));
    BlueprintDeployRequest request =
        new BlueprintDeployRequest()
            .tenantDatacenterGrantId(grantId)
            .stackName("data")
            .inputs(Map.of());
    addNode("pve1");
    addNode("pve2");

    assertThrows(
        TooFewNodesForGroupsException.class,
        () -> deployments.deploy(tenantId, blueprint.getId(), request));
    assertNothingSaved();

    addNode("pve3");
    UUID stack = deployments.deploy(tenantId, blueprint.getId(), request).getStackId();
    assertEquals(
        2,
        count(
            "SELECT count(*) FROM vms v JOIN placement_groups g ON g.id = v.placement_group_id"
                + " WHERE g.stack_id = ? AND g.name = 'data-db' AND g.strength = 'REQUIRED'",
            stack));
  }

  private void addNode(String name) {
    db.update(
        "INSERT INTO nodes (cluster_id, provider_id, name, external_id, status)"
            + " SELECT c.id, c.provider_id, ?, ?, 'READY' FROM node_clusters c"
            + " JOIN datacenters d ON d.node_cluster_id = c.id WHERE d.id = ?",
        name,
        name,
        datacenterId);
  }

  private void assertNothingSaved() {
    assertEquals(
        0, count("SELECT count(*) FROM stack WHERE tenant_datacenter_grant_id = ?", grantId));
    assertEquals(
        0, count("SELECT count(*) FROM vms WHERE tenant_datacenter_grant_id = ?", grantId));
    verifyNoInteractions(orchestrator);
  }

  @Test
  void vmNamesAreTakenUntilTheVmIsDeleted() {
    Blueprint blueprint = blueprint("shop");
    UUID vmId = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status)"
            + " VALUES (?, ?, 'shop-db', '{}', 'STOPPED')",
        vmId,
        grantId);

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> deploy(blueprint, "shop", Map.of()));
    assertTrue(refused.getMessage().contains("shop-db"));

    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", vmId);
    assertEquals(3, deploy(blueprint, "shop", Map.of()).getVms().size());
  }

  @Test
  void aStackOutlivesItsBlueprint() {
    Blueprint blueprint = blueprint("shop");
    UUID stackId = deploy(blueprint, "shop", Map.of("servers", 1)).getStackId();

    blueprints.delete(tenantId, blueprint.getId());

    assertNull(
        db.queryForObject("SELECT blueprint_id FROM stack WHERE id = ?", UUID.class, stackId));
    assertEquals(2, count("SELECT count(*) FROM vms WHERE stack_id = ?", stackId));
  }

  @Test
  void blueprintsAreNamedOncePerTenantAndHiddenFromOthers() {
    Blueprint blueprint = blueprint("shop");
    assertThrows(IllegalStateException.class, () -> blueprint("shop"));

    UUID other = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", other, "tenant-" + other);
    blueprints.create(other, new BlueprintWrite().name("shop").definition(YAML));
    assertEquals(1, blueprints.list(other).size());
    assertThrows(EntityNotFoundException.class, () -> blueprints.get(other, blueprint.getId()));
    assertThrows(EntityNotFoundException.class, () -> blueprints.delete(other, blueprint.getId()));

    db.update("DELETE FROM tenants WHERE id = ?", other);
    assertEquals(0, count("SELECT count(*) FROM blueprint WHERE tenant_id = ?", other));
  }

  @Test
  void updatingChangesTheInputs() {
    Blueprint blueprint = blueprint("shop");
    assertEquals(3, blueprint.getInputs().size());

    Blueprint updated =
        blueprints.update(
            tenantId,
            blueprint.getId(),
            new BlueprintWrite()
                .name("shop")
                .definition(
                    "{formatVersion: 1, resources: {a: {type: vm, disks: [{sizeGb: 1}]}}}"));

    assertEquals(List.of(), updated.getInputs());
    assertEquals(List.of(), blueprints.get(tenantId, blueprint.getId()).getInputs());
  }

  @Test
  void theSubnetListOfAStackHasTheSubnetsOpenToAllStacks() {
    UUID stackId = UUID.randomUUID();
    assertEquals(1, subnetService.listByVpcForStack(tenantId, vpcId, stackId).size());

    db.update("DELETE FROM subnet_rbac WHERE subnet_id = ?", subnetId);
    assertEquals(0, subnetService.listByVpcForStack(tenantId, vpcId, stackId).size());
  }

  private int count(String sql, Object... args) {
    return db.queryForObject(sql, Integer.class, args);
  }
}
