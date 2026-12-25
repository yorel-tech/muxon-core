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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.providers.usage.VmUsageSample;
import com.yorel.muxon.services.alerts.AlertEvaluationJob;
import com.yorel.muxon.services.alerts.AlertService;
import com.yorel.muxon.services.alerts.AlertSettingsService;
import com.yorel.muxon.services.alerts.AlertSeverity;
import com.yorel.muxon.services.metrics.PlatformMetrics;
import com.yorel.muxon.services.metrics.VmMetricsService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Alerts from the database to a webhook, the Prometheus endpoint and a VM's usage history. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "muxon.metrics.scrape-token=scrape-me",
      "management.endpoints.web.exposure.include=health,prometheus",
      // The jobs are called by the tests themselves.
      "muxon.alerts.initial-delay-ms=3600000",
      "muxon.metrics.initial-delay-ms=3600000"
    })
@ActiveProfiles("test")
class MonitoringIntegrationTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private AlertEvaluationJob job;
  @Autowired private AlertService alerts;
  @Autowired private AlertSettingsService settings;
  @Autowired private PlatformMetrics platformMetrics;
  @Autowired private VmMetricsService vmMetrics;
  @Autowired private ProviderRepository providers;

  @LocalServerPort private int port;

  private final List<String> received = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private String serverUrl;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          received.add(new String(exchange.getRequestBody().readAllBytes()));
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.createContext(
        "/api2/json",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          String data =
              path.endsWith("/rrddata")
                  ? "[{\"time\":60,\"cpu\":0.5,\"mem\":1,\"maxmem\":2}]"
                  : "[{\"type\":\"qemu\",\"node\":\"pve1\",\"vmid\":100}]";
          byte[] body = ("{\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    serverUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
    settings.save(false, null, false, null, null, AlertSeverity.WARNING);
    db.update("DELETE FROM alerts");
  }

  @Test
  void anAlertOpensIsSentAndResolves() {
    settings.save(false, null, true, serverUrl + "/hook", "key", AlertSeverity.WARNING);
    UUID providerId = provider(serverUrl);
    UUID clusterId = UUID.randomUUID();
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name, resources) VALUES (?, ?, 'c1', ?::jsonb)",
        clusterId,
        providerId,
        "{\"storage\":{\"totalGb\":100,\"availableGb\":10}}");
    UUID nodeId = UUID.randomUUID();
    db.update(
        "INSERT INTO nodes (id, provider_id, cluster_id, name, status)"
            + " VALUES (?, ?, ?, 'pve1', 'DOWN')",
        nodeId,
        providerId,
        clusterId);
    UUID jobTarget = UUID.randomUUID();
    db.update(
        "INSERT INTO jobs (job_type, status, target_entity_type, target_entity_id,"
            + " error_message, completed_at)"
            + " VALUES ('VM_START', 'FAILED', 'VM', ?, 'boom', now())",
        jobTarget);

    job.evaluate();
    job.evaluate();
    job.send();

    // Other tests share the database; only this provider's alerts and this job's are looked at.
    var open =
        alerts.list(true, null, 1, 100).getContent().stream()
            .filter(a -> Set.of(clusterId, nodeId, jobTarget).contains(a.getResourceId()))
            .toList();
    assertEquals(
        List.of("CLUSTER_STORAGE_HIGH", "JOB_FAILED", "NODE_DOWN"),
        open.stream().map(a -> a.getRule()).sorted().toList());
    assertEquals(
        List.of("NODE_DOWN"),
        open.stream()
            .filter(a -> a.getSeverity().equals("CRITICAL"))
            .map(a -> a.getRule())
            .toList());
    assertEquals(
        3, received.stream().filter(body -> mentions(body, clusterId, nodeId, jobTarget)).count());
    assertTrue(received.stream().allMatch(body -> body.contains("\"alert.opened\"")));
    assertNotNull(alerts.acknowledge(open.getFirst().getId(), "ada").getAcknowledgedAt());

    received.clear();
    db.update("UPDATE nodes SET status = 'READY', last_seen_at = now() WHERE id = ?", nodeId);
    job.evaluate();
    job.send();

    assertEquals(
        1,
        alerts.list(false, null, 1, 100).getContent().stream()
            .filter(a -> a.getResourceId().equals(nodeId))
            .count());
    assertTrue(
        received.stream().anyMatch(b -> b.contains("\"alert.resolved\"") && mentions(b, nodeId)),
        received.toString());

    // The node stops being read while the provider keeps its status.
    db.update("UPDATE nodes SET last_seen_at = now() - interval '1 hour' WHERE id = ?", nodeId);
    job.evaluate();
    assertTrue(
        alerts.list(true, null, 1, 100).getContent().stream()
            .anyMatch(
                a ->
                    a.getRule().equals("PROVIDER_UNREACHABLE")
                        && a.getResourceId().equals(providerId)));

    db.update("DELETE FROM jobs WHERE target_entity_id = ?", jobTarget);
    db.update("DELETE FROM providers WHERE id = ?", providerId);
  }

  private static boolean mentions(String body, UUID... resources) {
    return Arrays.stream(resources).anyMatch(id -> body.contains(id.toString()));
  }

  @Test
  void prometheusReadsThePlatformMetricsWithTheToken() throws Exception {
    UUID providerId = provider(serverUrl);
    platformMetrics.refresh();

    assertEquals(401, scrape(null).statusCode());
    assertEquals(401, scrape("Bearer wrong").statusCode());
    HttpResponse<String> response = scrape("Bearer scrape-me");
    assertEquals(200, response.statusCode());
    assertTrue(response.body().contains("muxon_providers{status=\"ACTIVE\"}"), response.body());
    assertTrue(response.body().contains("jvm_memory_used_bytes"));

    db.update("DELETE FROM providers WHERE id = ?", providerId);
  }

  @Test
  void aVmsHistoryIsReadFromItsProvider() {
    UUID providerId = provider(serverUrl);
    UUID clusterId = UUID.randomUUID();
    UUID datacenterId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID grantId = UUID.randomUUID();
    UUID vmId = UUID.randomUUID();
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'c2')",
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
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, external_id)"
            + " VALUES (?, ?, 'web', '{}', 'ACTIVE', '100')",
        vmId,
        grantId);

    List<VmUsageSample> samples = vmMetrics.read(tenantId, vmId, "hour");

    assertEquals(1, samples.size());
    assertEquals(50.0, samples.getFirst().cpuPercent());
  }

  private UUID provider(String endpoint) {
    ProviderEntity provider = new ProviderEntity();
    provider.setName("p-" + UUID.randomUUID());
    provider.setType(ProviderType.PROXMOX);
    provider.setEndpoint(endpoint);
    provider.setCredentials(Map.of("apiToken", "t"));
    provider.setStatus("ACTIVE");
    return providers.save(provider).getId();
  }

  private HttpResponse<String> scrape(String authorization) throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/prometheus"));
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
