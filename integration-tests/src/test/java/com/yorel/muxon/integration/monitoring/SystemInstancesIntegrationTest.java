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
package com.yorel.muxon.integration.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.db.instances.InstanceReporter;
import com.yorel.muxon.security.ApiTokenSecrets;
import com.yorel.muxon.security.IdpAccountStatus;
import com.yorel.muxon.services.alerts.AlertEvaluationJob;
import com.yorel.muxon.services.alerts.AlertService;
import com.yorel.muxon.services.instances.DatabaseCopiesJob;
import com.yorel.muxon.services.instances.ExpectedCopies;
import com.yorel.muxon.services.instances.PlatformInstancesService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The copies of Muxon through the API, and the alert about a missing one. It has a database of its
 * own with a real replica, because the copies of the other tests would report in theirs.
 */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "muxon.server=ha1",
      "muxon.version=1.2.0",
      "muxon.instances.expected=core-services=1,orchestrator=2,console-proxy=1,database=2",
      // The jobs are called by the tests themselves.
      "muxon.instances.database-initial-delay-ms=3600000",
      "muxon.alerts.initial-delay-ms=3600000"
    })
@ActiveProfiles("test")
@DirtiesContext
@EnabledIfDockerAvailable
class SystemInstancesIntegrationTest {

  private static final DockerImageName IMAGE = DockerImageName.parse("postgres:18");
  private static final String REPLICA = "muxon-db-2";

  private static Network network;
  private static PostgreSQLContainer<?> primary;
  private static GenericContainer<?> replica;

  @Autowired private JdbcTemplate db;
  @Autowired private InstanceReporter reporter;
  @Autowired private DatabaseCopiesJob databaseJob;
  @Autowired private AlertEvaluationJob alertJob;
  @Autowired private AlertService alerts;
  @Autowired private ObjectMapper json;
  @LocalServerPort private int port;
  @MockitoBean private IdpAccountStatus accounts;

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) throws Exception {
    network = Network.newNetwork();
    primary = new PostgreSQLContainer<>(IMAGE).withNetwork(network).withNetworkAliases("primary");
    primary.start();
    primary.execInContainer(
        "bash", "-c", "echo 'host replication all all trust' >> \"$PGDATA/pg_hba.conf\"");
    primary.execInContainer(
        "psql", "-U", primary.getUsername(), "-c", "SELECT pg_reload_conf()", "postgres");
    replica =
        new GenericContainer<>(IMAGE)
            .withNetwork(network)
            .withCreateContainerCmdModifier(command -> command.withUser("postgres"))
            .withEnv("PGDATA", "/tmp/replica")
            .withCommand(
                "bash",
                "-c",
                "pg_basebackup -d 'host=primary user=%s application_name=%s' -D $PGDATA -R"
                        .formatted(primary.getUsername(), REPLICA)
                    + " && exec postgres")
            .waitingFor(Wait.forLogMessage(".*started streaming WAL.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2));
    replica.start();
    registry.add("spring.datasource.url", primary::getJdbcUrl);
    registry.add("spring.datasource.username", primary::getUsername);
    registry.add("spring.datasource.password", primary::getPassword);
  }

  @AfterAll
  static void stop() {
    replica.stop();
    primary.stop();
    network.close();
  }

  @BeforeEach
  void otherServices() {
    when(accounts.isActive(any())).thenReturn(true);
    db.update("DELETE FROM alerts");
    db.update("DELETE FROM database_copies");
    db.update("DELETE FROM service_instances WHERE id <> ?", reporter.id());
    // This copy has run for a while.
    db.update("UPDATE service_instances SET started_at = now() - interval '1 hour'");
    copy("orchestrator", "ha1", 0);
    copy("orchestrator", "ha2", 0);
    copy("console-proxy", "ha2", 0);
  }

  @Test
  void theApiListsTheCopiesAndTheReplica() throws Exception {
    JsonNode body = instances();

    assertEquals("COMPLETE", body.path("redundancy").asString());
    JsonNode own = find(body.path("instances"), "id", reporter.id().toString());
    assertEquals("core-services", own.path("service").asString());
    assertEquals("ha1", own.path("server").asString());
    assertEquals("1.2.0", own.path("version").asString());
    assertEquals("RUNNING", own.path("state").asString());
    JsonNode database = body.path("database");
    assertEquals(2, database.path("running").asInt());
    assertTrue(database.path("readable").asBoolean());
    JsonNode replica = find(database.path("replicas"), "name", REPLICA);
    assertEquals("streaming", replica.path("state").asString());
  }

  @Test
  void aSilentCopyIsMissingUntilAnotherReplacesIt() throws Exception {
    UUID lost = copy("orchestrator", "ha3", 61);
    // Three were there and two are expected.
    assertEquals("COMPLETE", instances().path("redundancy").asString());

    db.update("DELETE FROM service_instances WHERE service = 'orchestrator' AND server = 'ha2'");
    JsonNode body = instances();

    assertEquals("REDUCED", body.path("redundancy").asString());
    assertEquals(
        "MISSING", find(body.path("instances"), "id", lost.toString()).path("state").asString());
    assertEquals(1, find(body.path("services"), "service", "orchestrator").path("running").asInt());

    copy("orchestrator", "ha2", 0);
    assertEquals("COMPLETE", instances().path("redundancy").asString());
  }

  @Test
  void onlySystemAdministratorsSeeTheCopies() throws Exception {
    UUID tenant = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "t-" + tenant);

    assertEquals(401, call(null).statusCode());
    assertEquals(403, call(signIn("tenant:admin", "TENANT", tenant)).statusCode());
  }

  @Test
  void aCopyThatIsAwayForTwoMinutesRaisesOneAlertUntilItIsBack() {
    databaseJob.record();
    UUID lost = UUID.randomUUID();
    db.update("DELETE FROM service_instances WHERE service = 'orchestrator' AND server = 'ha2'");
    insert(lost, "orchestrator", "ha2", 110);
    alertJob.evaluate();
    assertEquals(List.of(), openAlerts());

    seen(lost, 121);
    alertJob.evaluate();
    alertJob.evaluate();
    assertEquals(
        List.of(
            "Muxon may not survive the loss of another server. Copies running:"
                + " orchestrator 1 of 2 (missing on ha2)"),
        openAlerts());

    // The server comes back with new copies; the old row stays for a day.
    copy("orchestrator", "ha2", 0);
    alertJob.evaluate();
    assertEquals(List.of(), openAlerts());
  }

  @Test
  void aCopyThatIsReplacedOnPurposeRaisesNoAlert() {
    databaseJob.record();
    db.update(
        "UPDATE service_instances SET stopped_at = now(), last_seen_at = now() - interval '50 s'"
            + " WHERE service = 'orchestrator' AND server = 'ha2'");

    alertJob.evaluate();

    assertEquals(List.of(), openAlerts());
  }

  @Test
  void aReplicaThatIsAwayForTwoMinutesRaisesTheAlert() {
    databaseJob.record();
    replicaIsGone(true);
    try {
      databaseJob.record();
      alertJob.evaluate();
      assertEquals(List.of(), openAlerts());

      db.update("UPDATE database_copies SET complete_at = complete_at - interval '121 seconds'");
      databaseJob.record();
      alertJob.evaluate();
      assertEquals(1, openAlerts().size());
      assertTrue(openAlerts().getFirst().endsWith("database 1 of 2"), openAlerts().toString());
    } finally {
      replicaIsGone(false);
    }
    databaseJob.record();
    alertJob.evaluate();
    assertEquals(List.of(), openAlerts());
  }

  @Test
  void rightAfterAStartNothingCountsAsLost() {
    db.update("DELETE FROM service_instances WHERE service <> 'core-services'");
    db.update("UPDATE service_instances SET started_at = now()");

    alertJob.evaluate();

    assertEquals(List.of(), openAlerts());
  }

  @Test
  void withoutTheRoleTheReplicasAreOnlyCounted() {
    db.execute("CREATE ROLE plain LOGIN PASSWORD 'plain'");
    db.execute("GRANT SELECT ON service_instances TO plain");
    var plain =
        new JdbcTemplate(new DriverManagerDataSource(primary.getJdbcUrl(), "plain", "plain"));

    var database =
        new PlatformInstancesService(
                plain, new ExpectedCopies("database=2"), Duration.ofSeconds(60))
            .current()
            .database();

    assertFalse(database.readable());
    assertEquals(2, database.running());
  }

  private void replicaIsGone(boolean gone) {
    var docker = replica.getDockerClient();
    if (gone) {
      docker.pauseContainerCmd(replica.getContainerId()).exec();
      db.query("SELECT pg_terminate_backend(pid) FROM pg_stat_replication", row -> {});
    } else {
      docker.unpauseContainerCmd(replica.getContainerId()).exec();
    }
    long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (replicas() != (gone ? 0 : 1)) {
      if (System.nanoTime() > end) {
        throw new IllegalStateException("The replica did not " + (gone ? "go" : "come back"));
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private int replicas() {
    return db.queryForObject(
        "SELECT count(*) FROM pg_stat_replication WHERE state = 'streaming'", Integer.class);
  }

  private List<String> openAlerts() {
    return alerts.list(true, null, 1, 100).getContent().stream()
        .filter(alert -> alert.getRule().equals("REDUNDANCY_LOST"))
        .map(alert -> alert.getMessage())
        .toList();
  }

  private UUID copy(String service, String server, int silentSeconds) {
    UUID id = UUID.randomUUID();
    insert(id, service, server, silentSeconds);
    return id;
  }

  private void insert(UUID id, String service, String server, int silentSeconds) {
    db.update(
        "INSERT INTO service_instances"
            + " (id, service, name, server, version, started_at, last_seen_at)"
            + " VALUES (?, ?, ?, ?, '1.2.0', now() - interval '1 hour',"
            + " now() - make_interval(secs => ?))",
        id,
        service,
        service + "-" + id,
        server,
        silentSeconds);
  }

  private void seen(UUID id, int silentSeconds) {
    db.update(
        "UPDATE service_instances SET last_seen_at = now() - make_interval(secs => ?) WHERE id = ?",
        silentSeconds,
        id);
  }

  private static JsonNode find(JsonNode list, String field, String value) {
    return StreamSupport.stream(list.spliterator(), false)
        .filter(item -> item.path(field).asString().equals(value))
        .findFirst()
        .orElseThrow(() -> new AssertionError(value + " is not in " + list));
  }

  private JsonNode instances() throws Exception {
    HttpResponse<String> response = call(signIn("system:admin", "SYSTEM", null));
    assertEquals(200, response.statusCode(), response.body());
    return json.readTree(response.body());
  }

  private HttpResponse<String> call(String token) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/system/instances"));
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String signIn(String role, String scopeType, UUID scope) {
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
        "user@example.com");
    db.update(
        "INSERT INTO role_bindings (role_name, subject_id, scope_type, scope_id)"
            + " VALUES (?, ?, ?::role_scope, ?)",
        role,
        userId.toString(),
        scopeType,
        scope);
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
}
