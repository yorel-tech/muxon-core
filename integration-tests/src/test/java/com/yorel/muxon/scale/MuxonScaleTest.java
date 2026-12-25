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
package com.yorel.muxon.scale;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.tests.BaseIntegrationTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The v1 scale test: many tenants and VMs on a three-node Proxmox cluster, simulated by {@link
 * FakePveCluster}. It times VM requests, how long the worker takes to create them all, and the
 * reads the console makes afterwards, and writes a report to {@code build/reports/scale}.
 */
@Tag("scale")
class MuxonScaleTest extends BaseIntegrationTest {

  private final ScaleSettings settings = ScaleSettings.from(System.getenv());
  private final Map<String, LatencyStats> stats = new LinkedHashMap<>();
  private String token;
  private Instant tokenTaken = Instant.EPOCH;

  private record Tenant(String id, String grantId, int vms) {}

  @Test
  void hundredTenantsAndTwoThousandVms() throws Exception {
    try (FakePveCluster proxmox = new FakePveCluster(settings.proxmoxTaskTime())) {
      setupBase();
      String datacenterId = connectCluster(proxmox);
      List<Tenant> tenants = createTenants(datacenterId);

      Instant requested = Instant.now();
      Map<String, String> vms = requestVms(tenants);
      Duration accepting = Duration.between(requested, Instant.now());
      String states = waitForVms();
      Duration provisioning = Duration.between(requested, Instant.now());

      read(tenants, vms, datacenterId);
      List<String> leaks = isolationProblems(tenants);
      Path report = report(proxmox, accepting, provisioning, states);
      System.out.println(Files.readString(report));

      assertEquals(Map.of(), firstFailures(), "Requests that failed");
      assertEquals("ACTIVE|" + settings.vms(), states, "VM states");
      assertEquals(settings.vms(), proxmox.runningVms(), "VMs running on the cluster");
      assertEquals(List.of(), leaks, "Tenants that see the wrong VMs");
      // The nodes are alike and so are the VMs, so each node gets an equal share.
      proxmox
          .vmsPerNode()
          .forEach(
              (node, count) ->
                  assertTrue(
                      Math.abs(count - settings.vms() / 3.0) < 1,
                      node + " has " + count + " VMs: " + proxmox.vmsPerNode()));
      stats.forEach(
          (name, latency) -> {
            if (name.startsWith("Read")) {
              assertTrue(
                  latency.percentile(95) <= settings.readP95Budget().toMillis(),
                  name + " p95 is " + latency.percentile(95) + " ms");
            }
          });
    }
  }

  private String connectCluster(FakePveCluster proxmox) {
    Response provider =
        send(
            "Create provider",
            201,
            () ->
                api()
                    .body(
                        Map.of(
                            "name",
                            "scale-" + shortId(),
                            "type",
                            "PROXMOX",
                            "endpoint",
                            "https://" + hostAddress() + ":" + proxmox.port(),
                            "credentials",
                            Map.of(
                                "username", "root@pam",
                                "password", "secret",
                                "tlsFingerprint", proxmox.fingerprint())))
                    .post("/providers"));
    String providerId = provider.jsonPath().getString("id");
    String taskId =
        send("Sync provider", 202, () -> api().post("/providers/{id}/sync", providerId))
            .jsonPath()
            .getString("taskId");
    waitFor(
        "Provider sync",
        Duration.ofMinutes(5),
        () -> api().get("/tasks/{id}", taskId).jsonPath().getString("status"),
        "COMPLETED"::equals);
    String clusterId =
        api().get("/providers/{id}/node-clusters", providerId).jsonPath().getString("items[0].id");
    return send(
            "Create datacenter",
            201,
            () ->
                api()
                    .body(
                        Map.of(
                            "name",
                            "scale-" + shortId(),
                            "nodeClusterId",
                            clusterId,
                            "capacity",
                            Map.of(
                                "totalCpus", 100_000,
                                "totalMemoryGb", 100_000,
                                "totalStorageGb", 1_000_000),
                            "settings",
                            Map.of("providerType", "PROXMOX")))
                    .post("/datacenters"))
        .jsonPath()
        .getString("id");
  }

  /**
   * The test machine as the containers see it: the gateway of their network. Testcontainers' own
   * port forwarding does not reach containers on a network of their own.
   */
  private static String hostAddress() {
    return environment
        .getCoreServices()
        .getContainerInfo()
        .getNetworkSettings()
        .getNetworks()
        .values()
        .iterator()
        .next()
        .getGateway();
  }

  private List<Tenant> createTenants(String datacenterId) throws Exception {
    String run = shortId();
    return inParallel(
        IntStream.range(0, settings.tenants())
            .<Callable<Tenant>>mapToObj(
                index ->
                    () -> {
                      String tenantId =
                          send(
                                  "Create tenant",
                                  201,
                                  () ->
                                      api()
                                          .body(
                                              Map.of(
                                                  "name", "scale-" + run + "-" + index,
                                                  "displayName", "Scale " + index))
                                          .post("/tenants"))
                              .jsonPath()
                              .getString("id");
                      int count = settings.vmsOfTenant(index);
                      String grantId =
                          send(
                                  "Grant datacenter",
                                  201,
                                  () ->
                                      api()
                                          .body(
                                              Map.of(
                                                  "tenantId",
                                                  tenantId,
                                                  "datacenterId",
                                                  datacenterId,
                                                  "access",
                                                  true,
                                                  "limits",
                                                  Map.of(
                                                      "maxCpus", count,
                                                      "maxMemoryGb", count,
                                                      "maxStorageGb", count,
                                                      "maxVms", count)))
                                          .post("/tenants/{id}/datacenters", tenantId))
                              .jsonPath()
                              .getString("id");
                      return new Tenant(tenantId, grantId, count);
                    })
            .toList());
  }

  /** Returns the requested VMs, as VM ID to tenant ID. */
  private Map<String, String> requestVms(List<Tenant> tenants) throws Exception {
    Map<String, String> vms = new ConcurrentHashMap<>();
    List<Callable<Void>> requests = new ArrayList<>();
    for (Tenant tenant : tenants) {
      for (int i = 0; i < tenant.vms(); i++) {
        String name = "vm-" + i + "-" + shortId();
        requests.add(
            () -> {
              Response created =
                  send(
                      "Request VM",
                      202,
                      () ->
                          api()
                              .body(
                                  Map.of(
                                      "name", name,
                                      "tenant_datacenter_grant_id", tenant.grantId(),
                                      "spec",
                                          Map.of(
                                              "compute", Map.of("cpus", 1, "memorySizeMb", 512),
                                              "storage",
                                                  Map.of(
                                                      "disks", List.of(Map.of("sizeMb", 1024))))))
                              .post("/tenants/{id}/vms", tenant.id()));
              vms.put(created.jsonPath().getString("id"), tenant.id());
              return null;
            });
      }
    }
    inParallel(requests);
    return vms;
  }

  /** Waits until no VM is waiting for the worker and returns the VMs counted by status. */
  private String waitForVms() {
    String query =
        "SELECT string_agg(status || '|' || n, ',' ORDER BY status)"
            + " FROM (SELECT status, count(*) AS n FROM vms GROUP BY status) counts";
    Instant[] printed = {Instant.EPOCH};
    return waitFor(
        "VMs to be created",
        settings.provisionTimeout(),
        () -> {
          String states = environment.sql(query);
          if (Instant.now().isAfter(printed[0].plusSeconds(60))) {
            System.out.println(Instant.now() + " VMs: " + states);
            printed[0] = Instant.now();
          }
          return states;
        },
        states -> !states.contains("PENDING") && !states.contains("PROVISIONING"));
  }

  private void read(List<Tenant> tenants, Map<String, String> vms, String datacenterId)
      throws Exception {
    List<Map.Entry<String, String>> sample = new ArrayList<>(vms.entrySet());
    Map<String, Function<Integer, Response>> reads = new LinkedHashMap<>();
    reads.put("Read tenant list", i -> api().get("/tenants"));
    reads.put(
        "Read a tenant's VMs",
        i -> api().get("/tenants/{id}/vms", tenants.get(i % tenants.size()).id()));
    reads.put(
        "Read one VM",
        i -> {
          Map.Entry<String, String> vm = sample.get(i * 7 % sample.size());
          return api().get("/tenants/{tenant}/vms/{vm}", vm.getValue(), vm.getKey());
        });
    reads.put("Read datacenter list", i -> api().get("/datacenters"));
    reads.put("Read one datacenter", i -> api().get("/datacenters/{id}", datacenterId));
    reads.put("Read task list", i -> api().get("/tasks"));
    for (Map.Entry<String, Function<Integer, Response>> read : reads.entrySet()) {
      inParallel(
          IntStream.range(0, settings.readSamples())
              .<Callable<Response>>mapToObj(
                  i -> () -> send(read.getKey(), 200, () -> read.getValue().apply(i)))
              .toList());
    }
  }

  private List<String> isolationProblems(List<Tenant> tenants) {
    List<String> problems = new ArrayList<>();
    for (Tenant tenant : tenants) {
      Response list = api().get("/tenants/{id}/vms", tenant.id());
      int total = list.jsonPath().getInt("total");
      if (total != tenant.vms()) {
        problems.add(tenant.id() + " sees " + total + " VMs, not " + tenant.vms());
      }
    }
    return problems;
  }

  private Path report(
      FakePveCluster proxmox, Duration accepting, Duration provisioning, String states)
      throws IOException {
    StringBuilder report = new StringBuilder("# Muxon scale run\n\n");
    report.append("- Tenants: %d, VMs: %d%n".formatted(settings.tenants(), settings.vms()));
    report.append("- Concurrent clients: %d%n".formatted(settings.clients()));
    report.append(
        "- Simulated Proxmox task time: %d ms%n".formatted(settings.proxmoxTaskTime().toMillis()));
    report.append(
        "- Test machine: %d CPUs%n".formatted(Runtime.getRuntime().availableProcessors()));
    report.append("- All VM requests accepted in: %d s%n".formatted(accepting.toSeconds()));
    report.append(
        "- All VMs created in: %d s (%.2f VMs/s)%n"
            .formatted(
                provisioning.toSeconds(), settings.vms() * 1000.0 / provisioning.toMillis()));
    report.append("- VMs by status: %s%n".formatted(states));
    report.append("- VMs per node: %s%n".formatted(proxmox.vmsPerNode()));
    report.append("- Proxmox calls with no answer: %s%n%n".formatted(proxmox.unknownRequests()));
    report.append("| Request | Count | Failed | p50 ms | p95 ms | p99 ms | Max ms |\n");
    report.append("|---|---|---|---|---|---|---|\n");
    stats.forEach((name, latency) -> report.append(latency.row(name)).append('\n'));
    firstFailures()
        .forEach((name, failure) -> report.append("\n%s failed: %s%n".formatted(name, failure)));
    Path directory = Files.createDirectories(Path.of("build", "reports", "scale"));
    return Files.writeString(directory.resolve("report.md"), report);
  }

  private Map<String, String> firstFailures() {
    Map<String, String> failures = new LinkedHashMap<>();
    stats.forEach(
        (name, latency) ->
            latency.failures().stream()
                .findFirst()
                .ifPresent(failure -> failures.put(name, failure)));
    return failures;
  }

  /** Sends a request and records how long it took, or why it failed. */
  private Response send(String name, int expected, Supplier<Response> request) {
    LatencyStats latency;
    synchronized (stats) {
      latency = stats.computeIfAbsent(name, key -> new LatencyStats());
    }
    Instant start = Instant.now();
    Response response = request.get();
    if (response.statusCode() == expected) {
      latency.record(Duration.between(start, Instant.now()));
    } else {
      String failure = response.statusCode() + " " + response.getBody().asString();
      latency.fail(failure);
      // Without what setup creates, the rest of the run means nothing.
      if (expected != 200 && !name.equals("Request VM")) {
        throw new AssertionError(name + " failed: " + failure);
      }
    }
    return response;
  }

  private RequestSpecification api() {
    return given().header("Authorization", "Bearer " + token()).contentType("application/json");
  }

  /** Tokens last a few minutes, much less than a run takes. */
  private synchronized String token() {
    if (Instant.now().isAfter(tokenTaken.plusSeconds(60))) {
      token = getAccessToken();
      tokenTaken = Instant.now();
    }
    return token;
  }

  private <T> List<T> inParallel(List<Callable<T>> calls) throws Exception {
    try (ExecutorService executor = Executors.newFixedThreadPool(settings.clients())) {
      List<T> results = new ArrayList<>();
      for (Future<T> result : executor.invokeAll(calls)) {
        results.add(result.get());
      }
      return results;
    }
  }

  private static <T> T waitFor(
      String what, Duration timeout, Supplier<T> state, java.util.function.Predicate<T> done) {
    Instant deadline = Instant.now().plus(timeout);
    while (true) {
      T current = state.get();
      if (done.test(current)) {
        return current;
      }
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError(what + " not done after " + timeout + ": " + current);
      }
      try {
        Thread.sleep(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  private static String shortId() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
