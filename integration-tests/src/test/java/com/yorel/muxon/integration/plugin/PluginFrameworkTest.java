/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.integration.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.StringValue;
import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.grpc.plugin.v1.ComputeProfilePage;
import com.yorel.muxon.grpc.plugin.v1.DirectoryEntry;
import com.yorel.muxon.grpc.plugin.v1.DirectoryPage;
import com.yorel.muxon.grpc.plugin.v1.DirectoryRequest;
import com.yorel.muxon.grpc.plugin.v1.GetInstallationRequest;
import com.yorel.muxon.grpc.plugin.v1.Installation;
import com.yorel.muxon.grpc.plugin.v1.PluginDirectoryServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginEmailServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginHostServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.SendEmailRequest;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.plugin.sdk.IdentityStore;
import com.yorel.muxon.plugin.sdk.PluginIdentity;
import com.yorel.muxon.sample.Faults;
import com.yorel.muxon.sample.SamplePlugin;
import com.yorel.muxon.security.ApiTokenSecrets;
import com.yorel.muxon.security.IdpAccountStatus;
import com.yorel.muxon.services.SmtpMailer;
import com.yorel.muxon.services.alerts.AlertCondition;
import com.yorel.muxon.services.alerts.AlertConditionSource;
import com.yorel.muxon.services.alerts.AlertRule;
import com.yorel.muxon.services.plugin.ActivePlugins;
import com.yorel.muxon.services.plugin.PluginCheckKinds;
import com.yorel.muxon.services.plugin.PluginChecks;
import com.yorel.muxon.services.plugin.PluginHealthMonitorService;
import com.yorel.muxon.services.plugin.PluginHostServer;
import com.yorel.muxon.services.plugin.PluginRequests;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The sample plugin in Core: real certificates, real calls in both directions, real roles. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.task.scheduling.enabled=false",
      "muxon.plugins.circuit-breaker.cooldown-seconds=1"
    })
@ActiveProfiles("test")
@Import(PluginFrameworkTest.Edition.class)
class PluginFrameworkTest extends StorageIntegrationTestBase {

  /** The real kinds of request are in the enterprise edition. */
  @TestConfiguration
  static class Edition {
    @Bean
    PluginCheckKinds testKinds() {
      return () -> Set.of("VM_CREATE");
    }
  }

  private static final String PLUGINS = "/api/v1/admin/plugins";
  private static final Set<String> REQUIRED = Set.of("directory-reader", "api", "ui-extension");

  @Autowired private JdbcTemplate db;
  @Autowired private ObjectMapper json;
  @Autowired private ActivePlugins active;
  @Autowired private PluginChecks checks;
  @Autowired private PluginHealthMonitorService health;
  @Autowired private PluginHostServer host;
  @Autowired private PluginRequests requests;
  @Autowired private List<AlertConditionSource> alerts;
  @LocalServerPort private int port;
  @MockitoBean private IdpAccountStatus accounts;
  @MockitoBean private SmtpMailer mailer;

  private final UUID tenant = UUID.randomUUID();
  private final List<SamplePlugin> running = new ArrayList<>();
  private final Faults faults = new Faults();
  private String admin;
  private String operator;
  private String user;

  @BeforeEach
  void setUp() {
    when(accounts.isActive(any())).thenReturn(true);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "t-" + tenant);
    admin = signIn("system:admin", "SYSTEM", null);
    operator = signIn("workload:operator", "TENANT", tenant);
    user = signIn("workload:user", "TENANT", tenant);
  }

  @AfterEach
  void removeAll() throws Exception {
    running.forEach(SamplePlugin::close);
    for (JsonNode plugin : ok(call("GET", PLUGINS, null, admin))) {
      if (plugin.get("name").asString().equals(SamplePlugin.NAME)) {
        String path = PLUGINS + "/" + plugin.get("id").asString();
        call("POST", path + "/disable", null, admin);
        assertEquals(204, call("DELETE", path, null, admin).statusCode());
      }
    }
    db.update("DELETE FROM plugin_requests");
    db.update("DELETE FROM plugin_emails");
    db.update("DELETE FROM tenants WHERE name LIKE 'many-%'");
  }

  // ── Helpers ─────────────────────────────────────────────────────────────────

  private record Registered(String path, int port, PluginIdentity identity) {}

  /** A store that holds what Muxon handed over. */
  private record Given(PluginIdentity identity) implements IdentityStore {
    @Override
    public Optional<PluginIdentity> load() {
      return Optional.of(identity);
    }

    @Override
    public void save(PluginIdentity next) {
      throw new UnsupportedOperationException();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> manifest(String version, int port) {
    Map<String, Object> manifest = new Yaml().load(SamplePlugin.manifest());
    ((Map<String, Object>) manifest.get("metadata")).put("version", version);
    ((Map<String, Object>) ((Map<String, Object>) manifest.get("spec")).get("grpc"))
        .put("address", "localhost:" + port);
    return manifest;
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static PluginIdentity identity(JsonNode bundle) {
    return PluginIdentity.fromPem(
        bundle.get("certificate").asString(),
        bundle.get("privateKey").asString(),
        bundle.get("caCertificate").asString());
  }

  private Registered register(String version) throws Exception {
    int pluginPort = freePort();
    HttpResponse<String> response =
        call("POST", PLUGINS, Map.of("manifest", manifest(version, pluginPort)), admin);
    assertEquals(201, response.statusCode(), response.body());
    JsonNode body = json.readTree(response.body());
    JsonNode certificate = body.get("certificate");
    return new Registered(
        PLUGINS + "/" + body.get("plugin").get("id").asString(),
        pluginPort,
        certificate.isNull() ? null : identity(certificate));
  }

  private SamplePlugin start(String version, int pluginPort, PluginIdentity identity)
      throws Exception {
    SamplePlugin sample =
        new SamplePlugin(
            new SamplePlugin.Settings(
                version, pluginPort, "localhost:" + host.port(), new Given(identity), null, null),
            faults);
    running.add(sample);
    return sample;
  }

  private HttpResponse<String> activate(Registered plugin, String... optional) throws Exception {
    Set<String> accepted = new HashSet<>(REQUIRED);
    accepted.addAll(Set.of(optional));
    return call(
        "POST", plugin.path() + "/activate", Map.of("acceptedCapabilities", accepted), admin);
  }

  private Registered activeSample(String... optional) throws Exception {
    Registered plugin = register("1.0.0");
    start("1.0.0", plugin.port(), plugin.identity());
    assertEquals("ACTIVE", ok(activate(plugin, optional)).get("status").asString());
    return plugin;
  }

  private String inTenant(String path) {
    return "/api/v1/tenants/" + tenant + "/plugins/sample" + path;
  }

  private int status(String method, String path, Object body, String token) throws Exception {
    return call(method, path, body, token).statusCode();
  }

  private PluginChecks.Result check(String content) {
    List<PluginChecks.Result> results =
        checks.ask(
            new PluginChecks.Question(
                "VM_CREATE",
                tenant,
                Set.of("sample:read", "vm:create"),
                false,
                false,
                StringValue.of(content)));
    return results.isEmpty() ? null : results.getFirst();
  }

  // ── Activation ──────────────────────────────────────────────────────────────

  @Test
  void aPluginHasToWorkBeforeItIsActive() throws Exception {
    Registered plugin = register("1.0.0");

    HttpResponse<String> notRunning = activate(plugin);
    assertEquals(422, notRunning.statusCode());
    assertTrue(notRunning.body().contains("cannot be reached"), notRunning.body());
    JsonNode shown = ok(call("GET", plugin.path(), null, admin));
    assertEquals("REGISTERED", shown.get("status").asString());
    assertTrue(shown.get("lastError").asString().contains("cannot be reached"));
    assertEquals(404, status("GET", inTenant("/items"), null, user));

    start("1.0.0", plugin.port(), plugin.identity());
    HttpResponse<String> notAccepted =
        call(
            "POST",
            plugin.path() + "/activate",
            Map.of("acceptedCapabilities", Set.of("api", "ui-extension")),
            admin);
    assertEquals(422, notAccepted.statusCode());
    assertTrue(notAccepted.body().contains("directory-reader"), notAccepted.body());

    faults.unhealthy = "no database";
    assertTrue(activate(plugin).body().contains("no database"));
    faults.unhealthy = null;
    JsonNode now = ok(activate(plugin));
    assertEquals("ACTIVE", now.get("status").asString());
    assertTrue(now.get("lastError").isNull());
  }

  @Test
  void onlyAdministratorsManagePlugins() throws Exception {
    assertEquals(403, status("GET", PLUGINS, null, user));
    assertEquals(403, status("POST", PLUGINS, Map.of("manifest", manifest("9", 1)), operator));
    assertEquals(400, status("POST", PLUGINS, Map.of("manifest", Map.of()), admin));
  }

  @Test
  void aPermissionThatMuxonHasCannotBeTaken() throws Exception {
    Registered plugin = register("1.0.0");
    start("1.0.0", plugin.port(), plugin.identity());
    db.update(
        "UPDATE plugins SET manifest ="
            + " replace(manifest::text, 'sample:read', 'vm:read')::jsonb WHERE name = 'sample'");

    HttpResponse<String> refused = activate(plugin);

    assertEquals(422, refused.statusCode());
    assertTrue(refused.body().contains("vm:read"), refused.body());
  }

  @Test
  void aNewVersionTakesOverOnlyWhenItWorks() throws Exception {
    Registered first = activeSample("email-sender");
    Registered second = register("1.1.0");
    assertNull(second.identity(), "the certificate belongs to the name");

    assertEquals(422, activate(second).statusCode());
    assertEquals(200, status("GET", inTenant("/items"), null, user));
    assertEquals("ACTIVE", ok(call("GET", first.path(), null, admin)).get("status").asString());

    start("1.1.0", second.port(), first.identity());
    ok(activate(second));
    assertEquals("DISABLED", ok(call("GET", first.path(), null, admin)).get("status").asString());
    assertEquals(200, status("GET", inTenant("/items"), null, user));
    assertEquals(
        Set.of("api", "directory-reader", "ui-extension"),
        active.find("sample").orElseThrow().accepted());
  }

  // ── API of the plugin ───────────────────────────────────────────────────────

  @Test
  void rolesDecideWhoReachesARoute() throws Exception {
    activeSample();
    UUID other = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", other, "t-" + other);
    String foreign = "/api/v1/tenants/" + other + "/plugins/sample/items";

    assertEquals(401, status("GET", inTenant("/items"), null, "mxn_wrong"));
    assertEquals(404, status("GET", inTenant("/nothing"), null, user));
    assertEquals(403, status("GET", foreign, null, user));
    assertEquals(403, status("POST", inTenant("/items"), Map.of("text", "a"), user));
    assertEquals(403, status("GET", "/api/v1/plugins/sample/overview", null, operator));

    HttpResponse<String> created =
        call("POST", inTenant("/items"), Map.of("text", "a \"b\" ü"), operator);
    assertEquals(201, created.statusCode(), created.body());
    String id = json.readTree(created.body()).get("id").asString();
    JsonNode item = ok(call("GET", inTenant("/items/" + id), null, user));
    assertEquals("a \"b\" ü", item.get("text").asString());
    JsonNode list = ok(call("GET", inTenant("/items"), null, user));
    assertEquals(1, list.get("permissions").size());
    assertEquals("sample:read", list.get("permissions").get(0).asString());
    assertEquals(404, status("GET", inTenant("/items/unknown"), null, user));
    assertEquals(422, status("POST", inTenant("/items"), Map.of("text", ""), operator));
    assertEquals(0, ok(call("GET", foreign, null, admin)).get("items").size());

    HttpResponse<String> report = call("GET", inTenant("/report"), null, user);
    assertEquals("text/csv", report.headers().firstValue("Content-Type").orElseThrow());
    assertTrue(
        report.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
    Map<String, Object> audited =
        db.queryForMap(
            "SELECT payload::text AS payload, tenant_id FROM audit_logs"
                + " WHERE action = 'plugin:request' AND tenant_id = ? LIMIT 1",
            tenant);
    assertTrue(audited.get("payload").toString().contains("POST /items"));
  }

  @Test
  void aServiceAccountHasTheRightsOfItsRole() throws Exception {
    activeSample();
    String robot = signIn("workload:user", "TENANT", tenant, "SERVICE_ACCOUNT");

    assertEquals(200, status("GET", inTenant("/items"), null, robot));
    assertEquals(403, status("POST", inTenant("/items"), Map.of("text", "a"), robot));
  }

  @Test
  void aBrokenPluginDoesNotShowItsInside() throws Exception {
    Registered plugin = activeSample();
    faults.wrongAnswers = true;
    assertEquals(502, status("GET", inTenant("/items"), null, user));
    faults.wrongAnswers = false;
    faults.failing = true;
    HttpResponse<String> failed = call("GET", inTenant("/items"), null, user);
    assertEquals(502, failed.statusCode());
    assertFalse(failed.body().contains("told to fail"), failed.body());
    faults.failing = false;
    assertEquals(200, status("GET", inTenant("/items"), null, user));

    running.forEach(SamplePlugin::close);
    assertEquals(503, status("GET", inTenant("/items"), null, user));
    ok(call("POST", plugin.path() + "/disable", null, admin));
    assertEquals(404, status("GET", inTenant("/items"), null, user));
  }

  @Test
  void aCustomRoleKeepsThePermissionWhileThePluginIsDisabled() throws Exception {
    Registered plugin = activeSample();
    String role = "reader-" + tenant;
    UUID roleId = UUID.randomUUID();
    db.update(
        "INSERT INTO custom_roles (id, name, scope_type) VALUES (?, ?, 'TENANT')", roleId, role);
    db.update(
        "INSERT INTO custom_role_permissions (role_id, action) VALUES (?, 'sample:read')", roleId);
    String reader = signIn(role, "TENANT", tenant);
    assertEquals(200, status("GET", inTenant("/items"), null, reader));

    ok(call("POST", plugin.path() + "/disable", null, admin));
    // What a restart does.
    active.reload();
    assertEquals(404, status("GET", inTenant("/items"), null, reader));
    ok(activate(plugin));
    assertEquals(200, status("GET", inTenant("/items"), null, reader));

    ok(call("POST", plugin.path() + "/disable", null, admin));
    assertEquals(204, status("DELETE", plugin.path(), null, admin));
    assertEquals(
        0,
        db.queryForObject(
            "SELECT count(*) FROM custom_role_permissions WHERE role_id = ?",
            Integer.class,
            roleId));
  }

  // ── Calls of the plugin ─────────────────────────────────────────────────────

  private static Status.Code refused(org.junit.jupiter.api.function.Executable call) {
    return assertThrows(StatusRuntimeException.class, call).getStatus().getCode();
  }

  @Test
  void aPluginReadsNamesPageByPage() throws Exception {
    db.update("INSERT INTO tenants (name) SELECT 'many-' || i FROM generate_series(1, 2500) i");
    Registered plugin = activeSample();
    var muxon = PluginDirectoryServiceGrpc.newBlockingStub(running.getFirst().plugin().muxon());

    Set<String> names = new HashSet<>();
    int entries = 0;
    int pages = 0;
    String token = "";
    do {
      DirectoryPage page =
          muxon.listTenants(
              DirectoryRequest.newBuilder().setPageSize(1000).setPageToken(token).build());
      page.getEntriesList().stream()
          .map(DirectoryEntry::getName)
          .filter(name -> name.startsWith("many-"))
          .forEach(names::add);
      entries += page.getEntriesCount();
      pages++;
      token = page.getNextPageToken();
    } while (!token.isEmpty());
    assertEquals(2500, names.size());
    assertEquals(
        db.queryForObject("SELECT count(*) FROM tenants WHERE NOT is_system", Integer.class),
        entries);
    assertEquals(3, pages);

    ComputeProfilePage profiles = muxon.listComputeProfiles(DirectoryRequest.getDefaultInstance());
    assertTrue(
        profiles.getProfilesList().stream()
            .anyMatch(p -> p.getName().equals("Medium") && p.getMemoryMb() == 4096));
    muxon.listDatacenters(DirectoryRequest.getDefaultInstance());
    muxon.listStorageClasses(DirectoryRequest.getDefaultInstance());
    muxon.listDeviceTypes(DirectoryRequest.getDefaultInstance());
    assertEquals(
        Status.Code.INVALID_ARGUMENT,
        refused(() -> muxon.listTenants(DirectoryRequest.newBuilder().setPageSize(1001).build())));

    ok(call("POST", plugin.path() + "/disable", null, admin));
    assertEquals(
        Status.Code.PERMISSION_DENIED,
        refused(() -> muxon.listTenants(DirectoryRequest.getDefaultInstance())));
  }

  @Test
  void aPluginKnowsWhatItMayDoAndNoMore() throws Exception {
    Registered plugin = activeSample();
    var muxon = running.getFirst().plugin().muxon();
    Installation installation =
        PluginHostServiceGrpc.newBlockingStub(muxon)
            .getInstallation(GetInstallationRequest.getDefaultInstance());
    assertEquals("core", installation.getEdition());
    assertFalse(installation.getEnterpriseReadOnly());
    assertEquals(REQUIRED, Set.copyOf(installation.getAcceptedCapabilitiesList()));

    var email = PluginEmailServiceGrpc.newBlockingStub(muxon);
    assertEquals(
        Status.Code.PERMISSION_DENIED,
        refused(() -> email.sendEmail(SendEmailRequest.getDefaultInstance())));
    Set<String> more = new HashSet<>(REQUIRED);
    more.add("email-sender");
    ok(call("PATCH", plugin.path(), Map.of("acceptedCapabilities", more), admin));
    assertEquals(
        Status.Code.INVALID_ARGUMENT,
        refused(() -> email.sendEmail(SendEmailRequest.getDefaultInstance())));
  }

  @Test
  void aPluginRenewsItsCertificateAndAResetEndsIt() throws Exception {
    Registered plugin = activeSample();
    SamplePlugin sample = running.getFirst();
    sample.plugin().renew();
    assertEquals(200, status("GET", inTenant("/items"), null, user));
    var muxon = PluginHostServiceGrpc.newBlockingStub(sample.plugin().muxon());
    muxon.getInstallation(GetInstallationRequest.getDefaultInstance());

    PluginIdentity next =
        identity(ok(call("POST", plugin.path() + "/reset-certificates", null, admin)));

    assertEquals(
        Status.Code.UNAUTHENTICATED,
        refused(() -> muxon.getInstallation(GetInstallationRequest.getDefaultInstance())));
    assertEquals(503, status("GET", inTenant("/items"), null, user));
    sample.close();
    start("1.0.0", plugin.port(), next);
    health.pollAll();
    assertEquals(200, status("GET", inTenant("/items"), null, user));
  }

  @Test
  void emailsGoToTheHoldersOfAPermissionOnce() throws Exception {
    Registered plugin = activeSample("email-sender");
    Map<String, String> notice =
        Map.of("operationId", "warning-1", "tenantId", tenant.toString(), "text", "Look here");
    String notices = "/api/v1/plugins/sample/notices";
    db.update("UPDATE system_settings SET smtp_host = NULL, smtp_enabled = true");
    assertEquals(409, status("POST", notices, notice, admin));
    db.update("UPDATE system_settings SET smtp_host = 'mail.example.com'");

    // The server is down at first, so the plugin can send the same again.
    org.mockito.Mockito.doThrow(new IllegalStateException("down"))
        .when(mailer)
        .send(any(), any(), any(), any());
    assertEquals(409, status("POST", notices, notice, admin));
    org.mockito.Mockito.reset(mailer);

    JsonNode sent = ok(call("POST", notices, notice, admin));
    JsonNode again = ok(call("POST", notices, notice, admin));

    assertEquals(2, sent.get("sent").asInt());
    assertEquals(sent, again);
    verify(mailer, times(2))
        .send(any(), anyString(), eq("[Muxon] A notice from the sample"), contains("Sample"));
    verifyNoMoreInteractions(mailer);

    var email = PluginEmailServiceGrpc.newBlockingStub(running.getFirst().plugin().muxon());
    SendEmailRequest foreign =
        SendEmailRequest.newBuilder()
            .setOperationId("x")
            .setPermission("vm:read")
            .setTenantId(tenant.toString())
            .setSubject("s")
            .setBody("b")
            .build();
    assertEquals(Status.Code.PERMISSION_DENIED, refused(() -> email.sendEmail(foreign)));
    db.update("UPDATE plugin_emails SET recipients = 499");
    SendEmailRequest oneTooMany =
        foreign.toBuilder().setPermission("sample:read").setOperationId("y").build();
    assertEquals(Status.Code.RESOURCE_EXHAUSTED, refused(() -> email.sendEmail(oneTooMany)));
    assertNotNull(plugin);
  }

  // ── Checks, health and alerts ───────────────────────────────────────────────

  @Test
  void checksCanBeSwitchedOnAndOffWhileThePluginRuns() throws Exception {
    Registered plugin = activeSample();
    assertNull(check("web"));

    Set<String> withChecks = new HashSet<>(REQUIRED);
    withChecks.add("request-check");
    JsonNode changed =
        ok(
            call(
                "PATCH",
                plugin.path(),
                Map.of("acceptedCapabilities", withChecks, "whenUnavailable", "REFUSE"),
                admin));
    assertEquals("REFUSE", changed.get("whenUnavailable").asString());
    assertEquals(PluginChecks.Decision.ALLOW, check("web").answer().decision());
    assertEquals(PluginChecks.Decision.REFUSE, check("forbidden").answer().decision());

    faults.wrongAnswers = true;
    assertFalse(check("web").answered());
    faults.wrongAnswers = false;
    faults.delay = Duration.ofSeconds(4);
    long start = System.nanoTime();
    PluginChecks.Result slow = check("web");
    assertFalse(slow.answered());
    assertTrue(slow.refuseWhenUnavailable());
    assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 3500);
    faults.delay = Duration.ZERO;

    running.forEach(SamplePlugin::close);
    assertFalse(check("web").answered());
    // It can be switched off although the plugin does not answer.
    ok(call("PATCH", plugin.path(), Map.of("acceptedCapabilities", REQUIRED), admin));
    assertNull(check("web"));
  }

  private List<AlertRule> alertsOf(String name) {
    return alerts.stream()
        .flatMap(source -> source.current(Instant.now()).stream())
        .filter(c -> name.equals(c.resourceName()) && "PLUGIN".equals(c.resourceType()))
        .map(AlertCondition::rule)
        .toList();
  }

  @Test
  void aPluginThatFailsThreeTimesIsDegradedUntilItAnswers() throws Exception {
    Registered plugin = activeSample("request-check");
    faults.unhealthy = "no database";
    for (int i = 0; i < 2; i++) {
      health.pollAll();
      assertFalse(active.find("sample").orElseThrow().degraded());
    }
    health.pollAll();

    assertTrue(active.find("sample").orElseThrow().degraded());
    JsonNode shown = ok(call("GET", plugin.path(), null, admin));
    assertEquals("DEGRADED", shown.get("status").asString());
    assertFalse(shown.get("lastHealthCheck").get("healthy").asBoolean());
    assertFalse(check("web").answered());
    // A plugin with checks has an alert of its own, from the edition that asks it.
    assertEquals(List.of(), alertsOf("sample"));
    ok(call("PATCH", plugin.path(), Map.of("acceptedCapabilities", REQUIRED), admin));
    assertEquals(List.of(AlertRule.PLUGIN_DOWN), alertsOf("sample"));

    faults.unhealthy = null;
    health.pollAll();
    assertFalse(active.find("sample").orElseThrow().degraded());
    db.update(
        "UPDATE plugin_certificates SET newest_ends_at = now() + interval '13 days'"
            + " WHERE plugin_name = 'sample'");
    assertEquals(List.of(AlertRule.PLUGIN_CERTIFICATE_ENDS), alertsOf("sample"));
    ok(call("POST", plugin.path() + "/disable", null, admin));
    assertEquals(List.of(), alertsOf("sample"));
  }

  // ── Pages ───────────────────────────────────────────────────────────────────

  private List<String> modules(String query, String token) throws Exception {
    return StreamSupport.stream(
            ok(call("GET", "/api/v1/ui/extensions" + query, null, token))
                .get("modules")
                .spliterator(),
            false)
        .map(m -> m.get("id").asString())
        .toList();
  }

  @Test
  void eachPortalGetsThePagesThatItsUserMaySee() throws Exception {
    Registered plugin = activeSample();
    String inThisTenant = "?tenantId=" + tenant;

    assertEquals(List.of("items"), modules(inThisTenant, user));
    assertEquals(List.of(), modules("", user));
    assertEquals(List.of("tenant", "overview"), modules("", admin));
    assertEquals(List.of(), modules("?tenantId=" + UUID.randomUUID(), user));

    JsonNode page =
        ok(call("GET", "/api/v1/ui/extensions" + inThisTenant, null, user)).get("modules").get(0);
    assertEquals("Compute", page.get("group").asString());
    String url = page.get("moduleUrl").asString();
    HttpResponse<String> code = call("GET", url, null, null);
    assertEquals(200, code.statusCode());
    assertTrue(code.body().contains("export function mount"));
    assertTrue(
        code.headers().firstValue("Content-Type").orElseThrow().startsWith("text/javascript"));
    assertTrue(code.headers().firstValue("Cache-Control").orElseThrow().contains("immutable"));

    ok(call("POST", plugin.path() + "/disable", null, admin));
    assertEquals(List.of(), modules(inThisTenant, user));
    assertEquals(404, status("GET", url, null, null));
  }

  // ── Requests of the kits ────────────────────────────────────────────────────

  @Test
  void aRequestOfTheKitIsCarriedOutWhenThePluginAnswers() throws Exception {
    int pluginPort = freePort();
    PluginIdentity identity =
        new com.yorel.muxon.plugins.PluginAuthority(db).issue(SamplePlugin.NAME);
    db.update(
        "INSERT INTO plugin_requests (plugin_name, enable, manifest, accepted)"
            + " VALUES ('sample', true, ?::jsonb, ?)",
        json.writeValueAsString(manifest("1.0.0", pluginPort)),
        new String[] {"api", "directory-reader", "ui-extension", "email-sender"});

    requests.carryOut();
    assertEquals(
        List.of(false), db.queryForList("SELECT done FROM plugin_requests", Boolean.class));
    start("1.0.0", pluginPort, identity);
    requests.carryOut();

    assertEquals(List.of(true), db.queryForList("SELECT done FROM plugin_requests", Boolean.class));
    assertEquals(200, status("GET", inTenant("/items"), null, user));

    // An upgrade keeps what was accepted, also when the plugin offers more.
    int nextPort = freePort();
    start("1.1.0", nextPort, identity);
    db.update(
        "UPDATE plugin_requests SET manifest = ?::jsonb, accepted = NULL, done = false",
        json.writeValueAsString(manifest("1.1.0", nextPort)));
    requests.carryOut();
    assertEquals("1.1.0", active.find("sample").orElseThrow().manifest().version());
    assertEquals(
        Set.of("api", "directory-reader", "ui-extension", "email-sender"),
        active.find("sample").orElseThrow().accepted());

    db.update("UPDATE plugin_requests SET enable = false, done = false");
    requests.carryOut();
    assertTrue(active.find("sample").isEmpty());
    // What an administrator switched off stays off after an upgrade.
    db.update("UPDATE plugin_requests SET enable = true, done = false");
    requests.carryOut();
    assertTrue(active.find("sample").isEmpty());
  }

  // ── Users and calls ─────────────────────────────────────────────────────────

  private String signIn(String role, String scope, UUID scopeId) {
    return signIn(role, scope, scopeId, "USER");
  }

  private String signIn(String role, String scope, UUID scopeId, String subject) {
    db.update(
        "INSERT INTO identity_providers (id, name, protocol, metadata)"
            + " SELECT gen_random_uuid(), 'test', 'OIDC', '{}'"
            + " WHERE NOT EXISTS (SELECT 1 FROM identity_providers)");
    UUID userId = UUID.randomUUID();
    db.update(
        "INSERT INTO idp_users (id, identity_provider_id, external_id, username, email)"
            + " SELECT ?, id, ?, ?, ? FROM identity_providers LIMIT 1",
        userId,
        "sub-" + userId,
        "user-" + userId,
        userId + "@example.com");
    db.update(
        "INSERT INTO role_bindings (role_name, subject_type, subject_id, scope_type, scope_id)"
            + " VALUES (?, ?::subject_type, ?, ?::role_scope, ?)",
        role,
        subject,
        userId.toString(),
        scope,
        scopeId);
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

  private HttpResponse<String> call(String method, String path, Object body, String token)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
