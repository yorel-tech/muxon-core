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
package com.yorel.muxon.integration.leases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.grpc.workflow.v1.JobResponse;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.security.ApiTokenSecrets;
import com.yorel.muxon.security.IdpAccountStatus;
import com.yorel.muxon.services.SmtpMailer;
import com.yorel.muxon.services.leases.LeaseEnforcer;
import com.yorel.muxon.services.leases.LeaseJob;
import com.yorel.muxon.services.leases.LeaseNotifier;
import com.yorel.muxon.services.leases.LeaseService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Leases through the API and the database: signed-in calls, the lease job and its emails. The
 * worker, the mail server and the identity provider are mocked.
 */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // The job is called by the tests themselves.
    properties = "muxon.leases.initial-delay-ms=3600000")
@ActiveProfiles("test")
class LeaseIntegrationTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private LeaseEnforcer enforcer;
  @Autowired private LeaseNotifier notifier;
  @Autowired private LeaseJob job;
  @Autowired private LeaseService leases;
  @Autowired private ObjectMapper json;
  @LocalServerPort private int port;

  @MockitoBean private VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub worker;
  @MockitoBean private SmtpMailer mailer;
  @MockitoBean private IdpAccountStatus accounts;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  private String operator;
  private String email;

  @BeforeEach
  void setUp() {
    // Leases of an earlier test must not be acted on by this one.
    db.update("DELETE FROM leases");
    when(accounts.isActive(any())).thenReturn(true);
    JobResponse accepted =
        JobResponse.newBuilder()
            .setJobId(UUID.randomUUID().toString())
            .setJobType("VM_CREATE")
            .setStatus("PENDING")
            .setEntityType("VM")
            .build();
    when(worker.createVM(any())).thenReturn(accepted);
    when(worker.powerOffVM(any())).thenReturn(accepted);
    when(worker.powerOnVM(any())).thenReturn(accepted);
    when(worker.resizeVM(any())).thenReturn(accepted);
    when(worker.changeDevice(any())).thenReturn(accepted);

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
    email = "op-" + UUID.randomUUID() + "@example.com";
    operator = signIn("workload:operator", tenantId, email);
  }

  @Test
  void aVmGetsRenewsAndLosesAnExpiryDate() throws Exception {
    UUID vmId = vm("ACTIVE", null);
    Instant first = now.plus(2, ChronoUnit.DAYS);

    JsonNode set = ok(call("PUT", vmLease(vmId), expiresAt(first), operator));
    assertEquals(first, Instant.parse(set.get("expiresAt").asString()));
    assertEquals("VM", set.get("source").asString());
    assertEquals(0, set.get("renewals").asInt());

    Instant later = now.plus(9, ChronoUnit.DAYS);
    assertEquals(
        1, ok(call("PUT", vmLease(vmId), expiresAt(later), operator)).get("renewals").asInt());
    JsonNode shown = ok(call("GET", vm(vmId), null, operator)).get("lease");
    assertEquals(later, Instant.parse(shown.get("expiresAt").asString()));
    assertFalse(shown.get("expired").asBoolean());

    assertEquals(204, call("DELETE", vmLease(vmId), null, operator).statusCode());
    JsonNode none = ok(call("GET", vm(vmId), null, operator)).get("lease");
    assertTrue(none == null || none.isNull());
  }

  @Test
  void onlyThoseWhoMayStopTheVmChangeItsDate() throws Exception {
    UUID vmId = vm("ACTIVE", null);
    String body = expiresAt(now.plus(2, ChronoUnit.DAYS));
    String user = signIn("workload:user", tenantId, "user@example.com");
    UUID otherTenant = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", otherTenant, "t-" + otherTenant);
    String stranger = signIn("tenant:admin", otherTenant, "stranger@example.com");

    assertEquals(403, call("PUT", vmLease(vmId), body, user).statusCode());
    assertEquals(403, call("PUT", vmLease(vmId), body, stranger).statusCode());
    assertEquals(
        404,
        call("PUT", "/api/v1/tenants/" + otherTenant + "/vms/" + vmId + "/lease", body, stranger)
            .statusCode());
    assertEquals(
        422, call("PUT", vmLease(vmId), expiresAt(now.minusSeconds(60)), operator).statusCode());
    assertEquals(0, db.queryForObject("SELECT count(*) FROM leases", Integer.class));
  }

  @Test
  void anOperatorCanChooseADatacenterForAVm() throws Exception {
    String datacenters = "/api/v1/tenants/" + tenantId + "/datacenters";
    JsonNode grants = ok(call("GET", datacenters + "?perPage=100", null, operator)).get("items");
    assertEquals(1, grants.size());
    assertEquals(grantId.toString(), grants.get(0).get("id").asString());

    // Reading is all, and only in the own tenant.
    assertEquals(
        403, call("DELETE", datacenters + "/" + datacenterId, null, operator).statusCode());
    assertEquals(
        403,
        call("GET", "/api/v1/tenants/" + UUID.randomUUID() + "/datacenters", null, operator)
            .statusCode());
  }

  /** The console shows everyone in a tenant its quotas, which are the limits of its grants. */
  @Test
  void workloadRolesReadTheQuotasOfTheirTenant() throws Exception {
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"maxVms\": 12}' WHERE id = ?", grantId);
    String datacenters = "/api/v1/tenants/" + tenantId + "/datacenters";
    String user = signIn("workload:user", tenantId, "user@example.com");

    for (String token : List.of(operator, user)) {
      JsonNode grants = ok(call("GET", datacenters + "?perPage=100", null, token)).get("items");
      assertEquals(1, grants.size());
      assertEquals(12, grants.get(0).get("limits").get("maxVms").asInt());
    }

    String grant = datacenters + "/" + datacenterId;
    assertEquals(403, call("DELETE", grant, null, user).statusCode());
    String elsewhere = "/api/v1/tenants/" + UUID.randomUUID() + "/datacenters";
    assertEquals(403, call("GET", elsewhere, null, user).statusCode());
  }

  @Test
  void aDeletedVmCannotBeDeletedAgain() throws Exception {
    UUID vmId = vm("DELETED", null);

    HttpResponse<String> response = call("DELETE", vm(vmId), null, operator);

    assertEquals(409, response.statusCode(), response.body());
    assertEquals("ILLEGAL_STATE", json.readTree(response.body()).get("code").asString());
    verify(worker, never()).deleteVM(any());
    assertEquals(
        "DELETED", db.queryForObject("SELECT status FROM vms WHERE id = ?", String.class, vmId));
  }

  @Test
  void aVmIsCreatedWithAnExpiryDate() throws Exception {
    Instant end = now.plus(3, ChronoUnit.DAYS);
    String request =
        """
        {"name": "web", "tenant_datacenter_grant_id": "%s", "expires_at": "%s",
         "spec": {"compute": {"cpus": 1, "memorySizeMb": 512},
                  "storage": {"disks": [{"name": "root", "sizeMb": 5120}]}}}
        """
            .formatted(grantId, end);

    HttpResponse<String> response =
        call("POST", "/api/v1/tenants/" + tenantId + "/vms", request, operator);

    assertEquals(202, response.statusCode(), response.body());
    String vmId = json.readTree(response.body()).get("id").asString();
    assertEquals(
        end,
        db.queryForObject(
                "SELECT expires_at FROM leases WHERE vm_id = ?::uuid",
                java.sql.Timestamp.class,
                vmId)
            .toInstant());
  }

  /** Only Enterprise has approval rules. In Core, requests do not wait and notes are ignored. */
  @Test
  void nothingNeedsApprovalInCore() throws Exception {
    JsonNode capabilities = ok(call("GET", "/api/v1/me/capabilities", null, operator));
    for (String flag : List.of("manageRules", "decideAny", "decide")) {
      assertFalse(capabilities.get("approval").get(flag).asBoolean(), flag);
    }

    JsonNode created =
        carriedOut(
            call(
                "POST",
                "/api/v1/tenants/" + tenantId + "/vms",
                """
                {"name": "large", "tenant_datacenter_grant_id": "%s", "approval_note": "Please",
                 "spec": {"compute": {"cpus": 64, "memorySizeMb": 65536},
                          "storage": {"disks": [{"name": "root", "sizeMb": 5120}]}}}
                """
                    .formatted(grantId),
                operator));
    UUID vmId = UUID.fromString(created.get("id").asString());
    db.update("UPDATE vms SET status = 'STOPPED', external_id = '100' WHERE id = ?", vmId);

    String resize = "{\"cpus\": 96, \"approvalNote\": \"Please\"}";
    carriedOut(call("POST", vm(vmId) + "/resize", resize, operator));
    String disk = "{\"sizeMb\": 10240, \"approvalNote\": \"Please\"}";
    carriedOut(call("POST", vm(vmId) + "/disks", disk, operator));

    ok(call("PUT", vmLease(vmId), expiresAt(now.plus(2, ChronoUnit.DAYS)), operator));
    Instant later = now.plus(90, ChronoUnit.DAYS);
    JsonNode renewed =
        ok(
            call(
                "PUT",
                vmLease(vmId),
                "{\"expiresAt\": \"" + later + "\", \"approvalNote\": \"Please\"}",
                operator));
    assertEquals(later, Instant.parse(renewed.get("expiresAt").asString()));
    assertFalse(renewed.hasNonNull("approval"));
  }

  private JsonNode carriedOut(HttpResponse<String> response) {
    assertEquals(202, response.statusCode(), response.body());
    JsonNode answer = json.readTree(response.body());
    assertFalse(answer.hasNonNull("approval"), response.body());
    return answer;
  }

  @Test
  void theOwnerIsWarnedOnceAndTheVmStopsWhenItExpires() throws Exception {
    mailServer();
    UUID vmId = vm("ACTIVE", null);
    Instant end = now.plus(30, ChronoUnit.DAYS);
    ok(call("PUT", vmLease(vmId), expiresAt(end), operator));

    run(end.minus(Duration.ofDays(8)));
    verify(mailer, never()).send(any(), any(), any(), any());

    run(end.minus(Duration.ofDays(7)));
    run(end.minus(Duration.ofDays(6)));
    verify(mailer).send(any(), eq(email), contains("expires on"), any());
    run(end.minus(Duration.ofHours(20)));
    verify(mailer, org.mockito.Mockito.times(2)).send(any(), eq(email), contains("expires"), any());
    verify(worker, never()).powerOffVM(any());

    run(end);
    verify(worker).powerOffVM(argThat(r -> r.getVmId().equals(vmId.toString())));
    verify(mailer).send(any(), eq(email), contains("has expired"), any());

    // The worker is busy with the first stop.
    clearInvocations(worker);
    db.update(
        "INSERT INTO jobs (job_type, status, target_entity_type, target_entity_id)"
            + " VALUES ('VM_STOP', 'RUNNING', 'VM', ?)",
        vmId);
    run(end.plusSeconds(60));
    verify(worker, never()).powerOffVM(any());
    verify(worker, never()).deleteVM(any());
  }

  @Test
  void anExpiredVmStartsOnlyAfterItIsRenewed() throws Exception {
    UUID vmId = vm("STOPPED", null);
    ok(call("PUT", vmLease(vmId), expiresAt(now.plus(1, ChronoUnit.DAYS)), operator));
    db.update("UPDATE leases SET expires_at = now() - interval '1 minute' WHERE vm_id = ?", vmId);

    assertEquals(409, call("POST", vm(vmId) + "/start", null, operator).statusCode());

    ok(call("PUT", vmLease(vmId), expiresAt(now.plus(1, ChronoUnit.DAYS)), operator));
    ok(call("POST", vm(vmId) + "/start", null, operator));
  }

  @Test
  void theVmsOfAStackFollowTheStack() throws Exception {
    String stacks = "/api/v1/tenants/" + tenantId + "/datacenters/" + datacenterId + "/stacks";
    Instant end = now.plus(5, ChronoUnit.DAYS);
    HttpResponse<String> created =
        call("POST", stacks, "{\"name\": \"shop\", \"expiresAt\": \"" + end + "\"}", operator);
    assertEquals(201, created.statusCode(), created.body());
    JsonNode stack = json.readTree(created.body());
    assertEquals(end, Instant.parse(stack.get("lease").get("expiresAt").asString()));
    UUID stackId = UUID.fromString(stack.get("id").asString());
    UUID running = vm("ACTIVE", stackId);
    UUID stopped = vm("STOPPED", stackId);

    JsonNode shown = ok(call("GET", vm(running), null, operator)).get("lease");
    assertEquals("STACK", shown.get("source").asString());
    assertEquals(
        409,
        call("PUT", vmLease(running), expiresAt(now.plus(1, ChronoUnit.DAYS)), operator)
            .statusCode());

    run(end);
    verify(worker).powerOffVM(argThat(r -> r.getVmId().equals(running.toString())));
    verify(worker, never()).powerOffVM(argThat(r -> r.getVmId().equals(stopped.toString())));

    assertEquals(
        204, call("DELETE", stacks + "/" + stackId + "/lease", null, operator).statusCode());
    JsonNode none = ok(call("GET", vm(running), null, operator)).get("lease");
    assertTrue(none == null || none.isNull());
  }

  @Test
  void aStackDateReplacesThoseOfItsVms() throws Exception {
    UUID stackId = stack("old");
    UUID member = vm("ACTIVE", stackId);
    ok(call("PUT", vmLease(member), expiresAt(now.plus(1, ChronoUnit.DAYS)), operator));

    ok(
        call(
            "PUT",
            "/api/v1/tenants/%s/datacenters/%s/stacks/%s/lease"
                .formatted(tenantId, datacenterId, stackId),
            expiresAt(now.plus(8, ChronoUnit.DAYS)),
            operator));

    assertEquals(
        0, db.queryForObject("SELECT count(*) FROM leases WHERE vm_id = ?", Integer.class, member));
  }

  @Test
  void aDateForEverythingWithoutOneKeepsTheDatesThatAreThere() throws Exception {
    UUID stackId = stack("empty");
    UUID mixedStackId = stack("mixed");
    UUID inStack = vm("ACTIVE", stackId);
    UUID own = vm("ACTIVE", mixedStackId);
    UUID other = vm("STOPPED", mixedStackId);
    vm("DELETED", null);
    Instant later = now.plus(20, ChronoUnit.DAYS);
    ok(call("PUT", vmLease(own), expiresAt(later), operator));

    Instant end = now.plus(10, ChronoUnit.DAYS);
    assertEquals(2, leases.setWhereMissing(tenantId, end));
    assertEquals(0, leases.setWhereMissing(tenantId, end));

    assertEquals("STACK", lease(inStack).get("source").asString());
    assertEquals(later, Instant.parse(lease(own).get("expiresAt").asString()));
    assertEquals(end, Instant.parse(lease(other).get("expiresAt").asString()));
  }

  private JsonNode lease(UUID vmId) throws Exception {
    return ok(call("GET", vm(vmId), null, operator)).get("lease");
  }

  @Test
  void theLeaseOfADeletedVmIsRemovedAndOneCopyRunsTheJob() {
    UUID vmId = vm("ACTIVE", null);
    db.update(
        "INSERT INTO leases (vm_id, expires_at, set_at, created_at)"
            + " VALUES (?, now() - interval '1 day', now() - interval '9 days', now())",
        vmId);
    db.update(
        "INSERT INTO work_claims (name, claim_id, claimed_until)"
            + " VALUES ('job:LeaseJob.run', gen_random_uuid(), now() + interval '1 minute')");
    job.run();
    verify(worker, never()).powerOffVM(any());

    db.update("UPDATE vms SET status = 'DELETED' WHERE id = ?", vmId);
    db.update("DELETE FROM work_claims");
    job.run();
    verify(worker, never()).powerOffVM(any());
    assertEquals(0, db.queryForObject("SELECT count(*) FROM leases", Integer.class));
  }

  private void run(Instant at) {
    enforcer.run(at);
    notifier.sendDue(at);
  }

  private void mailServer() {
    if (db.update("UPDATE system_settings SET smtp_enabled = true, smtp_host = 'mail'") == 0) {
      db.update("INSERT INTO system_settings (smtp_enabled, smtp_host) VALUES (true, 'mail')");
    }
  }

  private UUID stack(String name) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO stack (id, tenant_datacenter_grant_id, name) VALUES (?, ?, ?)",
        id,
        grantId,
        name);
    return id;
  }

  private UUID vm(String status, UUID stackId) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, power_state,"
            + " external_id, stack_id) VALUES (?, ?, ?, '{}', ?::vm_status, 'UNKNOWN', ?, ?)",
        id,
        grantId,
        "vm-" + id,
        status,
        "100",
        stackId);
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

  private String vm(UUID vmId) {
    return "/api/v1/tenants/" + tenantId + "/vms/" + vmId;
  }

  private String vmLease(UUID vmId) {
    return vm(vmId) + "/lease";
  }

  private static String expiresAt(Instant time) {
    return "{\"expiresAt\": \"" + time + "\"}";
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
