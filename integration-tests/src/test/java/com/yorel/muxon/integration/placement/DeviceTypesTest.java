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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.grpc.workflow.v1.ChangeVMDeviceRequest;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.security.ApiTokenSecrets;
import com.yorel.muxon.security.IdpAccountStatus;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Device types and the devices of VMs through the API of Core, without the enterprise edition. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "muxon.leases.initial-delay-ms=3600000")
@ActiveProfiles("test")
class DeviceTypesTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private ObjectMapper json;
  @LocalServerPort private int port;
  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub worker;
  @MockitoBean private IdpAccountStatus accounts;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID nodeId = UUID.randomUUID();
  private final String types = "/api/v1/datacenters/" + datacenterId + "/device-types";
  private final String vms = "/api/v1/tenants/" + tenantId + "/vms/";
  private String system;
  private String admin;
  private String user;

  @BeforeEach
  void setUp() {
    when(accounts.isActive(any())).thenReturn(true);
    when(worker.changeDevice(any()))
        .thenAnswer(
            call -> JobResponse.newBuilder().setJobId(UUID.randomUUID().toString()).build());
    UUID providerId = UUID.randomUUID();
    UUID clusterId = UUID.randomUUID();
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
        "INSERT INTO nodes (id, cluster_id, provider_id, name, external_id, status, mem_mb, devices)"
            + " VALUES (?, ?, ?, 'pve1', 'pve1', 'READY', 65536, ?::jsonb)",
        nodeId,
        clusterId,
        providerId,
        """
        [{"source": "l40s", "taken": 0, "addresses": ["0000:41:00.0"]},
         {"source": "usb:dongle-a", "description": "CAD key", "taken": 0,
          "addresses": ["1-2/0529:0001"]},
         {"source": "usb:dongle-b", "taken": 0, "addresses": []}]
        """);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenantId, "t-" + tenantId);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id, limits)"
            + " VALUES (?, ?, ?, '{\"devices\": {\"dongle\": 1}}')",
        grantId,
        tenantId,
        datacenterId);
    system = signIn("system:admin", null);
    admin = signIn("tenant:admin", tenantId);
    user = signIn("workload:user", tenantId);
  }

  private static final String DONGLE =
      "{\"name\": \"dongle\", \"kind\": \"USB\", \"sources\": [\"dongle-a\", \"dongle-b\"]}";

  private JsonNode created(HttpResponse<String> response) {
    assertEquals(201, response.statusCode(), response.body());
    return json.readTree(response.body());
  }

  private UUID vm(String status) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, power_state,"
            + " external_id, node_id) VALUES (?, ?, ?, '{}', ?::vm_status, 'UNKNOWN', '100', ?)",
        id,
        grantId,
        "vm-" + id,
        status,
        nodeId);
    return id;
  }

  @Test
  void anAdministratorOffersUsbAndTheTenantDoesNotSeeWhatItStandsFor() throws Exception {
    JsonNode hardware =
        ok(call("GET", "/api/v1/datacenters/" + datacenterId + "/hardware", null, system));
    assertEquals(3, hardware.path("devices").size(), hardware.toString());

    JsonNode dongle = created(call("POST", types, DONGLE, system));
    assertEquals("USB", dongle.path("kind").asString());
    assertEquals(1, dongle.path("nodes").path(0).path("total").asInt(), dongle.toString());
    assertEquals("dongle-b", dongle.path("missing").path(0).path("source").asString());

    HttpResponse<String> pci =
        call("POST", types, "{\"name\": \"gpu\", \"source\": \"l40s\"}", system);
    assertEquals(422, pci.statusCode(), pci.body());
    assertTrue(pci.body().contains("Enterprise"), pci.body());
    assertEquals(403, call("GET", types, null, admin).statusCode());
    assertEquals(403, call("POST", types, DONGLE, admin).statusCode());

    HttpResponse<String> offered =
        call(
            "GET",
            "/api/v1/tenants/" + tenantId + "/datacenters/" + datacenterId + "/hardware-types",
            null,
            user);
    JsonNode type = ok(offered).path("deviceTypes").path(0);
    assertEquals("dongle", type.path("name").asString(), offered.body());
    assertEquals(1, type.path("limit").asInt());
    assertTrue(type.path("available").asBoolean());
    assertFalse(offered.body().contains("dongle-a"), offered.body());
    assertFalse(offered.body().contains("pve1"), offered.body());

    String own = types + "/" + dongle.path("id").asString();
    JsonNode changed =
        ok(
            call(
                "PUT",
                own,
                "{\"name\": \"dongle\", \"description\": \"CAD\", \"sources\": [\"dongle-a\"]}",
                system));
    assertEquals(0, changed.path("missing").size(), changed.toString());
    assertEquals(204, call("DELETE", own, null, system).statusCode());
    assertEquals(0, ok(call("GET", types, null, system)).size());
  }

  @Test
  void aUserAddsAndRemovesADeviceOfARunningVm() throws Exception {
    created(call("POST", types, DONGLE, system));
    UUID vm = vm("ACTIVE");
    String devices = vms + vm + "/devices";

    assertEquals(403, call("POST", devices, "{\"type\": \"dongle\"}", user).statusCode());
    assertEquals(422, call("POST", devices, "{\"type\": \"camera\"}", admin).statusCode());
    assertEquals(400, call("POST", devices, "{}", admin).statusCode());
    verifyNoInteractions(worker);

    HttpResponse<String> added = call("POST", devices, "{\"type\": \"dongle\"}", admin);
    assertEquals(202, added.statusCode(), added.body());
    ArgumentCaptor<ChangeVMDeviceRequest> sent =
        ArgumentCaptor.forClass(ChangeVMDeviceRequest.class);
    Mockito.verify(worker).changeDevice(sent.capture());
    assertEquals("device", sent.getValue().getDeviceKind());
    JsonNode shown = ok(call("GET", vms + vm, null, user));
    JsonNode device = shown.path("devices").path(0);
    assertEquals("dongle", device.path("type").asString(), shown.toString());
    assertEquals("USB", device.path("kind").asString());
    assertEquals("adding", device.path("state").asString());
    assertEquals("ACTIVE", shown.path("status").asString());
    assertFalse(shown.toString().contains("dongle-a"), shown.toString());

    // The change has to end first. Then the limit counts.
    assertEquals(409, call("POST", devices, "{\"type\": \"dongle\"}", admin).statusCode());
    db.update("UPDATE vm_devices SET state = NULL WHERE vm_id = ?", vm);
    HttpResponse<String> second = call("POST", devices, "{\"type\": \"dongle\"}", admin);
    assertEquals(422, second.statusCode(), second.body());
    assertEquals("QUOTA_EXCEEDED", json.readTree(second.body()).path("code").asString());
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"devices\": {\"dongle\": 5}}' WHERE id = ?",
        grantId);
    HttpResponse<String> none = call("POST", devices, "{\"type\": \"dongle\"}", admin);
    assertEquals(422, none.statusCode(), none.body());
    assertEquals("PLACEMENT_IMPOSSIBLE", json.readTree(none.body()).path("code").asString());
    assertFalse(none.body().contains("pve1"), none.body());

    assertEquals(404, call("DELETE", devices + "/3", null, admin).statusCode());
    assertEquals(202, call("DELETE", devices + "/0", null, admin).statusCode());
    assertEquals(
        "removing",
        ok(call("GET", vms + vm, null, user)).path("devices").path(0).path("state").asString());
    assertEquals(
        2,
        db.queryForObject(
            "SELECT count(*) FROM audit_logs WHERE action LIKE 'vm:device_%' AND tenant_id = ?",
            Integer.class, tenantId));
  }

  @Test
  void aVmOfAnotherTenantIsNotTouched() throws Exception {
    created(call("POST", types, DONGLE, system));
    UUID vm = vm("ACTIVE");
    UUID other = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", other, "t-" + other);
    String stranger = signIn("tenant:admin", other);

    assertEquals(
        403, call("POST", vms + vm + "/devices", "{\"type\": \"dongle\"}", stranger).statusCode());
    assertEquals(
        404,
        call(
                "POST",
                "/api/v1/tenants/" + other + "/vms/" + vm + "/devices",
                "{\"type\": \"dongle\"}",
                stranger)
            .statusCode());
    verifyNoInteractions(worker);
  }

  @Test
  void aStoppedVmKeepsTheGpuItHasAndCanGiveItBack() throws Exception {
    UUID type = UUID.randomUUID();
    db.update(
        "INSERT INTO device_types (id, datacenter_id, name, source) VALUES (?, ?, 'gpu', 'l40s')",
        type,
        datacenterId);
    UUID vm = vm("ACTIVE");
    db.update("INSERT INTO vm_devices (vm_id, slot, device_type_id) VALUES (?, 0, ?)", vm, type);
    db.update(
        "UPDATE vms SET spec = '{\"devices\": [{\"type\": \"gpu\", \"count\": 1}]}' WHERE id = ?",
        vm);

    assertEquals(409, call("DELETE", vms + vm + "/devices/0", null, admin).statusCode());
    db.update("UPDATE vms SET status = 'STOPPED' WHERE id = ?", vm);
    HttpResponse<String> more = call("POST", vms + vm + "/devices", "{\"type\": \"gpu\"}", admin);
    assertEquals(422, more.statusCode(), more.body());
    assertEquals(202, call("DELETE", vms + vm + "/devices/0", null, admin).statusCode());
  }

  /** A user with one role, on a tenant or the system, signed in with an API token. */
  private String signIn(String role, UUID tenant) {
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
        userId + "@example.com");
    db.update(
        "INSERT INTO role_bindings (role_name, subject_id, scope_type, scope_id)"
            + " VALUES (?, ?, ?::role_scope, ?)",
        role,
        userId.toString(),
        tenant == null ? "SYSTEM" : "TENANT",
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
