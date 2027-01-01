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
package com.yorel.muxon.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.scale.FakePveCluster;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

/** Installs the Helm chart on a Kubernetes cluster and uses Muxon through its public address. */
@Tag("kubernetes")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KubernetesInstallTest {

  private static final Path CHART = Path.of("..", "deploy", "helm", "muxon-core");
  private static final String IMAGES = "localhost:5000/yorel/";
  private static final String USER = "admin@muxon.dev";

  @TempDir static Path directory;

  private static K3sCluster cluster;
  private static FakePveCluster proxmox;
  private static Browser browser;
  private static String tenantId;
  private static String grantId;

  @BeforeAll
  static void install() throws Exception {
    List<String> images = new ArrayList<>();
    for (String name :
        List.of("core-services", "orchestrator", "console-proxy", "web", "muxon-initializer")) {
      images.add(IMAGES + name + ":0.1.0");
    }
    images.addAll(List.of("caddy:2-alpine", "postgres:18", "quay.io/keycloak/keycloak:26.4.0"));
    cluster = new K3sCluster(directory, images);
    proxmox = new FakePveCluster(Duration.ofMillis(50));
    cluster.kubectl("create", "namespace", "muxon");
    cluster.kubectl(
        "create",
        "secret",
        "generic",
        "muxon-secrets",
        "--namespace=muxon",
        "--from-literal=muxon-passphrase=" + UUID.randomUUID(),
        "--from-literal=muxon-oidc-secret=" + UUID.randomUUID(),
        "--from-literal=muxon-db-password=" + UUID.randomUUID(),
        "--from-literal=keycloak-admin-password=" + UUID.randomUUID(),
        "--from-literal=muxon-admin-password=first-password");
    chart();
    String authority =
        cluster.kubectl(
            "get", "secret", "muxon-ca", "--namespace=muxon", "-o", "jsonpath={.data.tls\\.crt}");
    browser =
        new Browser("https://" + cluster.address(), Base64.getDecoder().decode(authority.trim()));
  }

  @AfterAll
  static void remove() throws Exception {
    if (cluster != null) {
      System.out.println(cluster.kubectl("get", "pods", "--namespace=muxon", "-o", "wide"));
      cluster.close();
    }
    if (proxmox != null) {
      proxmox.close();
    }
  }

  private static void chart(String... settings) throws Exception {
    List<String> command =
        new ArrayList<>(
            List.of(
                "upgrade",
                "--install",
                "muxon",
                CHART.toString(),
                "--namespace=muxon",
                "--wait",
                "--timeout=10m",
                "--set=publicHost=" + cluster.address()));
    command.addAll(List.of(settings));
    try {
      cluster.helm(command.toArray(String[]::new));
    } catch (IllegalStateException e) {
      throw new AssertionError(
          e.getMessage()
              + cluster.kubectl("get", "pods", "--namespace=muxon")
              + cluster.kubectl(
                  "get", "events", "--namespace=muxon", "--field-selector=type=Warning"),
          e);
    }
  }

  @Test
  @Order(1)
  void anAdministratorSignsInAndCreatesAVm() throws Exception {
    browser.signInFirstTime(USER, "first-password", "Second-password-1");
    assertTrue(browser.get("/").body().contains("<html"), "The web console answers");

    String providerId =
        browser
            .api(
                "POST",
                "/providers",
                Map.of(
                    "name",
                    "pve",
                    "type",
                    "PROXMOX",
                    "endpoint",
                    "https://" + cluster.testMachine() + ":" + proxmox.port(),
                    "credentials",
                    Map.of(
                        "username", "root@pam",
                        "password", "secret",
                        "tlsFingerprint", proxmox.fingerprint())),
                201)
            .get("id")
            .asString();
    String task =
        browser
            .api("POST", "/providers/" + providerId + "/sync", null, 202)
            .get("taskId")
            .asString();
    await("the sync of the provider", "/tasks/" + task, "COMPLETED");
    String clusterId =
        browser
            .api("GET", "/providers/" + providerId + "/node-clusters", null, 200)
            .get("items")
            .get(0)
            .get("id")
            .asString();
    String datacenterId =
        browser
            .api(
                "POST",
                "/datacenters",
                Map.of(
                    "name",
                    "dc",
                    "nodeClusterId",
                    clusterId,
                    "capacity",
                    Map.of("totalCpus", 100, "totalMemoryGb", 100, "totalStorageGb", 1000),
                    "settings",
                    Map.of("providerType", "PROXMOX")),
                201)
            .get("id")
            .asString();
    tenantId =
        browser
            .api("POST", "/tenants", Map.of("name", "acme", "displayName", "Acme"), 201)
            .get("id")
            .asString();
    grantId =
        browser
            .api(
                "POST",
                "/tenants/" + tenantId + "/datacenters",
                Map.of(
                    "tenantId",
                    tenantId,
                    "datacenterId",
                    datacenterId,
                    "access",
                    true,
                    "limits",
                    Map.of("maxCpus", 50, "maxMemoryGb", 50, "maxStorageGb", 50, "maxVms", 50)),
                201)
            .get("id")
            .asString();

    createVm("first");
  }

  /** Every service gets a second copy, and then one copy of each is killed. */
  @Test
  @Order(2)
  void noRequestFailsWhileCopiesComeAndGo() throws Exception {
    AtomicInteger answered = new AtomicInteger();
    List<String> failed = new CopyOnWriteArrayList<>();
    try (Repeated api = new Repeated("/api/v1/tenants", answered, failed);
        Repeated web = new Repeated("/api/oidc-config", answered, failed)) {
      chart(
          "--set=coreServices.replicas=2",
          "--set=orchestrator.replicas=2",
          "--set=consoleProxy.replicas=2",
          "--set=web.replicas=2");
      createVm("with-two-copies");
      for (String service : List.of("core-services", "orchestrator", "web")) {
        String pod =
            cluster.kubectl(
                "get",
                "pods",
                "--namespace=muxon",
                "--selector=app=" + service,
                "-o",
                "jsonpath={.items[0].metadata.name}");
        cluster.kubectl("delete", "pod", pod, "--namespace=muxon", "--grace-period=0", "--force");
      }
      createVm("after-the-loss");
    }
    assertEquals(List.of(), failed);
    assertTrue(answered.get() > 100, answered + " requests");
  }

  private static void createVm(String name) throws Exception {
    String vmId =
        browser
            .api(
                "POST",
                "/tenants/" + tenantId + "/vms",
                Map.of(
                    "name",
                    name,
                    "tenant_datacenter_grant_id",
                    grantId,
                    "spec",
                    Map.of(
                        "compute", Map.of("cpus", 1, "memorySizeMb", 512),
                        "storage", Map.of("disks", List.of(Map.of("sizeMb", 1024))))),
                202)
            .get("id")
            .asString();
    await("VM " + name, "/tenants/" + tenantId + "/vms/" + vmId, "ACTIVE");
  }

  private static void await(String what, String path, String status) throws Exception {
    String current = null;
    for (int i = 0; i < 180; i++) {
      current = browser.api("GET", path, null, 200).get("status").asString();
      if (status.equals(current)) {
        return;
      }
      Thread.sleep(1000);
    }
    throw new AssertionError(what + " is " + current);
  }

  /** Sends the same request again and again, and notes every answer that is not a success. */
  private static final class Repeated implements AutoCloseable {
    private final Thread thread;

    Repeated(String path, AtomicInteger answered, List<String> failed) {
      thread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (!Thread.currentThread().isInterrupted()) {
                      try {
                        var answer = browser.get(path);
                        answered.incrementAndGet();
                        if (answer.statusCode() != 200) {
                          failed.add(path + " " + answer.statusCode() + " " + answer.body());
                        }
                        Thread.sleep(100);
                      } catch (InterruptedException e) {
                        return;
                      } catch (Exception e) {
                        failed.add(path + " " + e);
                      }
                    }
                  });
    }

    @Override
    public void close() throws InterruptedException {
      thread.interrupt();
      thread.join();
    }
  }
}
