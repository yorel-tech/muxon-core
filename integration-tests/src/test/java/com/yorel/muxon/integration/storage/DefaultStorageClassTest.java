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
package com.yorel.muxon.integration.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.BlueprintDeployRequest;
import com.yorel.muxon.api.model.BlueprintWrite;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DatacenterSettings;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.StorageClassOverrides;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.services.DatacentersService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.blueprint.BlueprintDeployService;
import com.yorel.muxon.services.blueprint.BlueprintService;
import com.yorel.muxon.services.storage.StorageClassesService;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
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
import org.springframework.web.server.ResponseStatusException;

/** The default storage class of a datacenter, from the setting to the saved VM. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class DefaultStorageClassTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private DatacentersService datacenters;
  @Autowired private StorageClassesService storageClasses;
  @Autowired private VmsService vms;
  @Autowired private BlueprintService blueprints;
  @Autowired private BlueprintDeployService deployments;

  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub orchestrator;
  @MockitoBean private AuthorizationService authorization;

  private final UUID datacenterId = UUID.randomUUID();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final String standard = "standard-" + UUID.randomUUID();
  private final String fast = "fast-" + UUID.randomUUID();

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
    for (String name : List.of(standard, fast)) {
      db.update(
          "INSERT INTO storage_classes (name, type, tier, features, capabilities, constraints)"
              + " VALUES (?, 'block', 'standard', '{}', '{}', '{}')",
          name);
      db.update(
          "INSERT INTO storage_overrides (storage_class_name, provider_type,"
              + " provider_storage_names) VALUES (?, 'proxmox', '{ceph}')",
          name);
    }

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

  private void setDefault(String name) {
    datacenters.updateDatacenterSettings(
        datacenterId, new DatacenterSettings().defaultStorageClass(name));
  }

  /** Creates a VM with one disk of 10 GB for each class. Null is a disk without one. */
  private UUID vm(String name, String... diskClasses) {
    return vms.createVm(
            tenantId,
            new VmCreateRequest()
                .name(name)
                .tenantDatacenterGrantId(grantId)
                .spec(
                    new VmSpec()
                        .compute(new ComputeSpec().cpus(1).memorySizeMb(512))
                        .storage(
                            new StorageSpec()
                                .disks(
                                    Stream.of(diskClasses)
                                        .map(c -> new DiskSpec().sizeMb(10240).storageClass(c))
                                        .toList()))))
        .getId();
  }

  private String classOf(UUID vm) {
    return db.queryForObject(
        "SELECT spec->'storage'->>'vmStorageClass' FROM vms WHERE id = ?", String.class, vm);
  }

  @Test
  void onlyNewVmsThatNameNoClassGetTheDefault() {
    UUID before = vm("before", (String) null);
    setDefault(standard);

    assertEquals(standard, classOf(vm("plain", (String) null)));
    UUID mixed = vm("mixed", fast, null);
    assertEquals(standard, classOf(mixed));
    assertEquals(
        fast,
        db.queryForObject(
            "SELECT spec->'storage'->'disks'->0->>'storageClass' FROM vms WHERE id = ?",
            String.class,
            mixed));
    assertNull(classOf(vm("named", fast)));
    assertNull(classOf(before));

    setDefault("");
    assertNull(datacenters.getDatacenterSettings(datacenterId).getDefaultStorageClass());
    assertNull(classOf(vm("after", (String) null)));
  }

  @Test
  void theLimitOfTheClassCountsTheVm() {
    setDefault(standard);
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = ?::jsonb WHERE id = ?",
        "{\"storageClassLimitsGb\": {\"" + standard + "\": 15}}",
        grantId);

    vm("first", (String) null);
    QuotaExceededException refused =
        assertThrows(QuotaExceededException.class, () -> vm("second", (String) null));
    assertTrue(
        refused.getViolations().containsKey("storageClassLimitsGb." + standard),
        refused.getViolations().toString());
  }

  @Test
  void aTenantWithoutTheDefaultHasToChoose() {
    setDefault(standard);
    db.update(
        "UPDATE tenant_datacenter_grants SET override_settings = ?::jsonb WHERE id = ?",
        "{\"storageClasses\": [\"" + fast + "\"]}",
        grantId);

    ResponseStatusException refused =
        assertThrows(ResponseStatusException.class, () -> vm("plain", (String) null));
    assertEquals(422, refused.getStatusCode().value());
    assertTrue(refused.getReason().contains(fast), refused.getReason());
    assertNull(classOf(vm("named", fast)));
  }

  @Test
  void blueprintsUseTheDefaultToo() {
    setDefault(standard);
    UUID blueprint =
        blueprints
            .create(
                tenantId,
                new BlueprintWrite()
                    .name("shop")
                    .definition(
                        "{formatVersion: 1, resources: {web: {type: vm, cpus: 1, memoryMb: 512,"
                            + " disks: [{sizeGb: 10}]}}}"))
            .getId();

    UUID stack =
        deployments
            .deploy(
                tenantId,
                blueprint,
                new BlueprintDeployRequest()
                    .tenantDatacenterGrantId(grantId)
                    .stackName("shop")
                    .inputs(Map.of()))
            .getStackId();

    assertEquals(
        standard,
        classOf(db.queryForObject("SELECT id FROM vms WHERE stack_id = ?", UUID.class, stack)));
  }

  @Test
  void theDefaultKeepsItsClassAndItsStorage() {
    setDefault(standard);

    assertThrows(IllegalStateException.class, () -> storageClasses.deleteStorageClass(standard));
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                storageClasses.replaceStorageClassOverrides(
                    standard, new StorageClassOverrides().storageClassName(standard)));
    assertTrue(refused.getMessage().contains("dc-" + datacenterId), refused.getMessage());

    setDefault(fast);
    storageClasses.deleteStorageClass(standard);
    assertEquals(fast, datacenters.getDatacenterSettings(datacenterId).getDefaultStorageClass());
  }

  @Test
  void aListOfTheDatacenterHasToHoldTheDefault() {
    setDefault(standard);
    DatacenterSettings without = new DatacenterSettings().storageClasses(List.of(fast));

    assertThrows(
        ResponseStatusException.class,
        () -> datacenters.updateDatacenterSettings(datacenterId, without));
    assertThrows(ResponseStatusException.class, () -> setDefault("unknown"));
    assertEquals(List.of(), datacenters.getDatacenterSettings(datacenterId).getStorageClasses());

    datacenters.updateDatacenterSettings(
        datacenterId, new DatacenterSettings().storageClasses(List.of(fast, standard)));
    setDefault(fast);
    DatacenterSettings saved = datacenters.getDatacenterSettings(datacenterId);
    assertEquals(fast, saved.getDefaultStorageClass());
    assertEquals(List.of(fast, standard), saved.getStorageClasses());
  }
}
