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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** What the Helm chart makes of its settings. */
@Tag("kubernetes")
class ChartRenderingTest {

  private static final String HOST = "--set=publicHost=muxon.example.com";

  private static String render(String... settings) throws Exception {
    List<String> command =
        new ArrayList<>(
            List.of(
                System.getenv().getOrDefault("MUXON_ITS_HELM", "helm"),
                "template",
                "muxon",
                "../deploy/helm/muxon-core",
                "--kube-version=1.34.1"));
    command.addAll(List.of(settings));
    return K3sCluster.run(Duration.ofMinutes(1), true, command.toArray(String[]::new));
  }

  private static long count(String chart, String text) {
    return Pattern.compile(Pattern.quote(text)).matcher(chart).results().count();
  }

  @Test
  void oneCopyOfEverythingByDefault() throws Exception {
    String chart = render(HOST);

    assertEquals(7, count(chart, "\nkind: Deployment\n"));
    assertEquals(7, count(chart, "\n  replicas: 1\n"));
    assertEquals(0, count(chart, "\nkind: PodDisruptionBudget\n"));
    assertTrue(chart.contains("https://muxon.example.com/realms/muxon-dev"));
    assertTrue(chart.contains("wss://muxon.example.com/ws/console"));
  }

  @Test
  void severalCopiesAreProtectedAndSpread() throws Exception {
    String chart =
        render(
            HOST,
            "--set=coreServices.replicas=3,orchestrator.replicas=3,consoleProxy.replicas=3",
            "--set=web.replicas=3,gateway.replicas=3,keycloak.replicas=2");

    assertEquals(6, count(chart, "\nkind: PodDisruptionBudget\n"));
    assertEquals(6, count(chart, "topologyKey: kubernetes.io/hostname"));
    assertEquals(0, count(chart, "minDomains:"));
  }

  /** Requests on an open connection to a lost copy wait until Linux gives it up. */
  @Test
  void theGatewayOpensAConnectionForEachRequest() throws Exception {
    assertTrue(render(HOST).contains("keepalive off"));
  }

  /** Every sign-in waits for a lost copy until Keycloak gives it up. */
  @Test
  void keycloakGivesUpALostCopyAfterSeconds() throws Exception {
    String chart = render(HOST, "--set=keycloak.replicas=2");

    assertTrue(chart.contains("{ name: KC_CACHE_CONFIG_FILE, value: muxon-cache.xml }"));
    assertTrue(chart.contains("mountPath: /opt/keycloak/conf/muxon-cache.xml"));
    assertTrue(chart.contains("<FD_ALL3 interval=\"1000\" timeout=\"5000\""));
    assertTrue(chart.contains("<transport stack=\"muxon\""));
  }

  @Test
  void copiesNeverShareAServerWhenTheNumberOfServersIsKnown() throws Exception {
    String chart = render(HOST, "--set=spreadOverServers=3,web.replicas=2,gateway.replicas=3");

    assertEquals(1, count(chart, "minDomains: 2\n"));
    assertEquals(1, count(chart, "minDomains: 3\n"));
  }

  @Test
  void theApiKnowsHowManyCopiesThereShouldBe() throws Exception {
    String chart =
        render(
            HOST,
            "--set=coreServices.replicas=2,orchestrator.replicas=3,database.copies=3",
            "--set=image.tag=1.2.0");

    assertTrue(
        chart.contains("value: \"core-services=2,orchestrator=3,console-proxy=1,database=3\""));
    // Every copy that reports says where it runs and what it is.
    assertEquals(3, count(chart, "fieldRef: { fieldPath: spec.nodeName }"));
    assertEquals(3, count(chart, "- name: MUXON_VERSION\n              value: \"1.2.0\"\n"));
  }

  @Test
  void anExternalDatabaseAndIdentityProviderReplaceTheBundledOnes() throws Exception {
    String chart =
        render(
            HOST,
            "--set=postgres.enabled=false,keycloak.enabled=false",
            "--set=database.url=jdbc:postgresql://db.example.com:5432/muxon",
            "--set=bootstrap.initialConfig.issuerUri=https://idp.example.com/realms/it");

    assertEquals(5, count(chart, "\nkind: Deployment\n"));
    assertTrue(chart.contains("url: \"jdbc:postgresql://db.example.com:5432/muxon\""));
    assertTrue(chart.contains("backchannelIssuerUri: \"\""));
    assertFalse(chart.contains("wait-for-keycloak"));
  }

  @Test
  void aNetworkShareHoldsTheImagesButNotTheSeedDisks() throws Exception {
    String chart = render(HOST, "--set=storage.nfs.server=nas.example.com,storage.nfs.path=/muxon");

    assertTrue(chart.contains("server: \"nas.example.com\""));
    // A share that is away gives errors instead of threads that hang.
    assertTrue(chart.contains("- soft"));
    assertTrue(chart.contains("--muxon.customization.seed-storage-path=/run/muxon/seeds"));
  }

  @Test
  void kernelSettingsReachEveryPodOfMuxon() throws Exception {
    assertEquals(0, count(render(HOST), "sysctls:"));

    String chart = render(HOST, "--set=podSysctls.net\\.ipv4\\.tcp_keepalive_time=10");

    // The bootstrap job and seven deployments
    assertEquals(8, count(chart, "- { name: net.ipv4.tcp_keepalive_time, value: \"10\" }"));
  }

  @Test
  void theCustomersCertificateReplacesTheAuthorityOfTheChart() throws Exception {
    String chart = render(HOST, "--set=gateway.tls.existingSecret=my-certificate");

    // The name on its own line, because muxon-cache starts the same way.
    assertTrue(render(HOST).contains("ame: muxon-ca\n"));
    assertFalse(chart.contains("ame: muxon-ca\n"));
    assertTrue(chart.contains("secretName: my-certificate"));
    assertTrue(chart.contains("/certs/tls.crt /certs/tls.key"));
  }

  @Test
  void theRealmHasTheAdministratorsOfTheInstall() throws Exception {
    String one = render(HOST, "--set=bootstrap.initialConfig.systemAdminUserName=ops@example.com");
    String two =
        render(
            HOST,
            "--set=bootstrap.initialConfig.systemAdminUserName=ops@example.com",
            "--set=bootstrap.initialConfig.tenantAdminUserName=team@example.com");

    assertTrue(one.contains("ops@example.com"));
    assertFalse(one.contains("@muxon.dev"));
    assertFalse(one.contains("MUXON_TENANT_ADMIN_PASSWORD"));
    assertTrue(two.contains("\\\"username\\\":\\\"team@example.com\\\""));
    assertTrue(two.contains("export MUXON_TENANT_ADMIN_PASSWORD"));
  }

  @Test
  void missingSettingsAreNamed() {
    Stream.of(
            List.of("publicHost is required"),
            List.of("database.url is required", HOST, "--set=postgres.enabled=false"),
            List.of("issuerUri is required", HOST, "--set=keycloak.enabled=false"))
        .forEach(
            example -> {
              var refused =
                  assertThrows(
                      IllegalStateException.class,
                      () -> render(example.subList(1, example.size()).toArray(String[]::new)));
              assertTrue(refused.getMessage().contains(example.getFirst()), refused.getMessage());
            });
  }
}
