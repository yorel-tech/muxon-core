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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.yorel.muxon.common.tls.HypervisorTls;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every Proxmox transport against a real HTTPS server with a self-signed certificate. */
class ProxmoxTlsTest {

  private static final char[] STORE_PASSWORD = "changeit".toCharArray();
  private static final AtomicInteger REQUESTS = new AtomicInteger();

  private static final List<String> URLS = new CopyOnWriteArrayList<>();

  private static HttpsServer server;
  private static X509Certificate certificate;

  /** Opens one connection with the given credentials. */
  private interface Transport {
    void connect(String endpoint, Map<String, String> credentials) throws Exception;
  }

  private static final Map<String, Transport> TRANSPORTS =
      Map.of(
          "PVE4J",
          (endpoint, credentials) ->
              ProxmoxClients.connect(endpoint, credentials).getNodes().getIndex().execute(),
          "PVE4J with token",
          (endpoint, credentials) -> {
            Map<String, String> token = new HashMap<>(credentials);
            token.put("apiToken", "root@pam!muxon=secret");
            ProxmoxClients.connect(endpoint, token).getNodes().getIndex().execute();
          },
          "API client",
          (endpoint, credentials) -> new ProxmoxApiClient(endpoint, credentials).get("/nodes"),
          "storage upload",
          (endpoint, credentials) -> {
            ProxmoxStorageUploader uploader = new ProxmoxStorageUploader();
            var session = uploader.authenticate(endpoint, credentials);
            Path file = Files.createTempFile("muxon", ".iso");
            try {
              uploader.upload(
                  endpoint, session, "pve", "local", "iso", "a.iso", file, "iso", sent -> {});
            } finally {
              Files.delete(file);
            }
          });

  @BeforeAll
  static void startServer(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("server.p12");
    Process keytool =
        new ProcessBuilder(
                List.of(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair",
                    "-alias",
                    "server",
                    "-keyalg",
                    "EC",
                    "-dname",
                    "CN=pve",
                    "-ext",
                    "SAN=ip:127.0.0.1",
                    "-validity",
                    "2",
                    "-storetype",
                    "PKCS12",
                    "-keystore",
                    store.toString(),
                    "-storepass",
                    new String(STORE_PASSWORD)))
            .redirectErrorStream(true)
            .start();
    String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, keytool.waitFor(), output);

    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(store)) {
      keyStore.load(in, STORE_PASSWORD);
    }
    certificate = (X509Certificate) keyStore.getCertificate("server");
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(keyStore, STORE_PASSWORD);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), null, null);

    server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(context));
    server.createContext(
        "/",
        exchange -> {
          REQUESTS.incrementAndGet();
          URLS.add(exchange.getRequestURI().toString());
          exchange.getRequestBody().readAllBytes();
          String path = exchange.getRequestURI().getPath();
          String body =
              path.endsWith("/access/ticket")
                  ? "{\"data\":{\"ticket\":\"PVE:t\",\"CSRFPreventionToken\":\"c\"}}"
                  : path.endsWith("/upload") ? "{\"data\":\"UPID:pve:1\"}" : "{\"data\":[]}";
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
  }

  @AfterAll
  static void stopServer() {
    server.stop(0);
  }

  @Test
  void refusesASelfSignedCertificateAndReportsItsFingerprint() throws Exception {
    assertRefused("127.0.0.1", Map.of(), HypervisorTls.fingerprint(certificate));
  }

  @Test
  void acceptsThePinnedCertificateUnderAnyHostName() throws Exception {
    String fingerprint = HypervisorTls.fingerprint(certificate);
    assertAccepted("127.0.0.1", Map.of(HypervisorTls.FINGERPRINT_KEY, fingerprint));
    assertAccepted(
        "localhost",
        Map.of(HypervisorTls.FINGERPRINT_KEY, fingerprint.replace(":", "").toLowerCase()));
  }

  @Test
  void refusesACertificateThatDoesNotMatchThePin() {
    assertRefused(
        "127.0.0.1",
        Map.of(HypervisorTls.FINGERPRINT_KEY, "00".repeat(32)),
        "does not match the saved fingerprint");
  }

  @Test
  void acceptsTheSavedCaOnlyForTheCertifiedHost() throws Exception {
    Map<String, String> ca = Map.of(HypervisorTls.CA_CERTIFICATE_KEY, pem(certificate));
    assertAccepted("127.0.0.1", ca);
    assertRefused("localhost", ca, "localhost");
  }

  @Test
  void acceptsAnythingOnlyWhenVerificationIsTurnedOff() {
    assertAccepted("localhost", Map.of(HypervisorTls.VERIFY_KEY, "false"));
  }

  @Test
  void neverPutsThePasswordInAUrl() {
    assertAccepted("localhost", Map.of(HypervisorTls.VERIFY_KEY, "false"));
    assertEquals(
        List.of(),
        URLS.stream().filter(url -> url.contains("password") || url.contains("secret")).toList());
  }

  @Test
  void neverTurnsOffHostNameChecksForTheWholeProcess() {
    assertAccepted("localhost", Map.of(HypervisorTls.VERIFY_KEY, "false"));
    assertNull(System.getProperty("jdk.internal.httpclient.disableHostnameVerification"));
  }

  @Test
  void connectionTestTellsTheOperatorTheFingerprint() throws Exception {
    var result =
        new ProxmoxProviderSdk()
            .testConnection(
                com.yorel.muxon.providers.ProviderConnectionInfo.builder()
                    .endpoint(endpoint("127.0.0.1"))
                    .credentials(credentials(Map.of()))
                    .connectionConfig(Map.of())
                    .build());
    assertEquals(false, result.success());
    assertTrue(
        result.message().contains("SHA-256 fingerprint: " + HypervisorTls.fingerprint(certificate)),
        result.message());
  }

  @Test
  void rejectsMalformedSettings() {
    assertThrows(
        IllegalArgumentException.class,
        () -> HypervisorTls.validate(Map.of(HypervisorTls.FINGERPRINT_KEY, "AA:BB")));
    assertThrows(
        IllegalArgumentException.class,
        () -> HypervisorTls.validate(Map.of(HypervisorTls.CA_CERTIFICATE_KEY, "not a cert")));
    assertThrows(
        IllegalArgumentException.class,
        () -> HypervisorTls.validate(Map.of(HypervisorTls.VERIFY_KEY, "no")));
  }

  private static void assertAccepted(String host, Map<String, String> tls) {
    TRANSPORTS.forEach(
        (name, transport) ->
            assertDoesNotThrow(() -> transport.connect(endpoint(host), credentials(tls)), name));
  }

  /** The connection must fail before any request, or the password would already be sent. */
  private static void assertRefused(String host, Map<String, String> tls, String reason) {
    REQUESTS.set(0);
    TRANSPORTS.forEach(
        (name, transport) -> {
          Exception e =
              assertThrows(
                  Exception.class, () -> transport.connect(endpoint(host), credentials(tls)), name);
          assertTrue(messages(e).contains(reason), name + ": " + messages(e));
          assertEquals(0, REQUESTS.get(), name);
        });
  }

  private static String messages(Throwable e) {
    StringBuilder text = new StringBuilder();
    for (Throwable t = e; t != null; t = t.getCause()) {
      text.append(t.getMessage()).append('\n');
    }
    return text.toString();
  }

  private static String endpoint(String host) {
    return "https://" + host + ":" + server.getAddress().getPort();
  }

  private static Map<String, String> credentials(Map<String, String> tls) {
    Map<String, String> credentials = new HashMap<>(tls);
    credentials.put("username", "root@pam");
    credentials.put("password", "secret");
    return credentials;
  }

  private static String pem(X509Certificate certificate) throws Exception {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n";
  }
}
