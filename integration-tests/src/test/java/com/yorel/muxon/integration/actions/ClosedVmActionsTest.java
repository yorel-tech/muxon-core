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
package com.yorel.muxon.integration.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.VmAction;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.security.ApiTokenSecrets;
import com.yorel.muxon.security.IdpAccountStatus;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.services.actions.VmActionPolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** An edition that closes actions on VMs, seen through the API. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "muxon.leases.initial-delay-ms=3600000")
@ActiveProfiles("test")
@Import(ClosedVmActionsTest.Edition.class)
class ClosedVmActionsTest extends StorageIntegrationTestBase {

  /** Closes what the test puts into the map. */
  @TestConfiguration
  static class Edition implements VmActionPolicy {
    private final Map<UUID, Set<VmAction>> closed = new ConcurrentHashMap<>();

    @Override
    public Map<UUID, Set<VmAction>> closedActions(Collection<UUID> vmIds) {
      return closed;
    }

    @Override
    public void check(UUID vmId, VmAction action) {
      if (closed.getOrDefault(vmId, Set.of()).contains(action)) {
        throw new VmActionClosedException("The blueprint of this VM does not allow it");
      }
    }
  }

  @Autowired private JdbcTemplate db;
  @Autowired private Edition edition;
  @Autowired private ObjectMapper json;
  @LocalServerPort private int port;
  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub worker;
  @MockitoBean private IdpAccountStatus accounts;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private String admin;

  @BeforeEach
  void setUp() {
    when(accounts.isActive(any())).thenReturn(true);
    UUID providerId = UUID.randomUUID();
    UUID clusterId = UUID.randomUUID();
    UUID datacenterId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint, status)"
            + " VALUES (?, ?, 'PROXMOX', 'https://127.0.0.1:1', 'INACTIVE')",
        providerId,
        "p-" + providerId);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'c')",
        clusterId,
        providerId);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenantId, "t-" + tenantId);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        grantId,
        tenantId,
        datacenterId);
    admin = signIn("tenant:admin", tenantId, "admin-" + tenantId + "@example.com");
  }

  @Test
  void aClosedActionIsRefusedForEveryoneWithItsOwnCode() throws Exception {
    UUID vmId = vm("STOPPED");
    edition.closed.put(vmId, Set.of(VmAction.values()));
    String vm = "/api/v1/tenants/" + tenantId + "/vms/" + vmId;

    for (HttpResponse<String> refused :
        List.of(
            call("POST", vm + "/resize", "{\"cpus\": 4}", admin),
            call("POST", vm + "/snapshots", "{\"name\": \"a\"}", admin),
            call("POST", vm + "/disks", "{\"sizeMb\": 1024}", admin),
            call("DELETE", vm + "/nics/1", null, admin),
            call("POST", vm + "/devices", "{\"type\": \"dongle\"}", admin),
            call("DELETE", vm + "/devices/0", null, admin),
            call("DELETE", vm, null, admin))) {
      assertEquals(403, refused.statusCode(), refused.body());
      assertEquals(
          "ACTION_NOT_ALLOWED_BY_BLUEPRINT",
          json.readTree(refused.body()).get("code").asString(),
          refused.body());
    }
    verifyNoInteractions(worker);
    assertEquals(
        VmAction.values().length,
        ok(call("GET", vm, null, admin)).get("restricted_actions").size());
  }

  @Test
  void theOtherActionsAndOtherVmsStayOpen() throws Exception {
    UUID closed = vm("ERROR");
    UUID other = vm("STOPPED");
    edition.closed.put(closed, Set.of(VmAction.DELETE));
    JobResponse accepted =
        JobResponse.newBuilder()
            .setJobId(UUID.randomUUID().toString())
            .setJobType("VM_DELETE")
            .setStatus("PENDING")
            .setEntityType("VM")
            .build();
    when(worker.deleteVM(any())).thenReturn(accepted);
    String vms = "/api/v1/tenants/" + tenantId + "/vms/";

    assertEquals(0, ok(call("GET", vms + other, null, admin)).get("restricted_actions").size());
    // A VM that could not be created can always be deleted.
    assertEquals(0, ok(call("GET", vms + closed, null, admin)).get("restricted_actions").size());
    HttpResponse<String> deleted = call("DELETE", vms + closed, null, admin);
    assertNotEquals(403, deleted.statusCode(), deleted.body());
    verify(worker).deleteVM(any());
  }

  private UUID vm(String status) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, power_state,"
            + " external_id) VALUES (?, ?, ?, '{}', ?::vm_status, 'UNKNOWN', '100')",
        id,
        grantId,
        "vm-" + id,
        status);
    return id;
  }

  /** A user with one role on a tenant, signed in with an API token. */
  private String signIn(String role, UUID tenant, String address) {
    UUID idpId =
        db.queryForList("SELECT id FROM identity_providers LIMIT 1", UUID.class).stream()
            .findFirst()
            .orElseGet(
                () -> {
                  UUID id = UUID.randomUUID();
                  db.update(
                      "INSERT INTO identity_providers (id, name, protocol, metadata)"
                          + " VALUES (?, 'test', 'OIDC', '{}')",
                      id);
                  return id;
                });
    UUID userId = UUID.randomUUID();
    db.update(
        "INSERT INTO idp_users (id, identity_provider_id, external_id, username, email)"
            + " VALUES (?, ?, ?, ?, ?)",
        userId,
        idpId,
        "sub-" + userId,
        "user-" + userId,
        address);
    db.update(
        "INSERT INTO role_bindings (role_name, subject_id, scope_type, scope_id)"
            + " VALUES (?, ?, 'TENANT', ?)",
        role,
        userId.toString(),
        tenant);
    String secret = ApiTokenSecrets.generate();
    db.update(
        "INSERT INTO api_tokens (id, user_id, name, token_hash, token_prefix, expires_at)"
            + " VALUES (?, ?, 'test', ?, ?, now() + interval '1 day')",
        UUID.randomUUID(),
        userId,
        ApiTokenSecrets.hash(secret),
        ApiTokenSecrets.shownPrefix(secret));
    return secret;
  }

  private JsonNode ok(HttpResponse<String> response) {
    assertEquals(200, response.statusCode(), response.body());
    return json.readTree(response.body());
  }

  private HttpResponse<String> call(String method, String path, String body, String token)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
