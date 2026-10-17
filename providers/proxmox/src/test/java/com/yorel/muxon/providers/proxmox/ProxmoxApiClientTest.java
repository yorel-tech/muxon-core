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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxApiClientTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  @Test
  void tokenAuthSendsAuthorizationHeaderAndUnwrapsEnvelope() {
    server.enqueueGet("/api2/json/nodes/pve1/network", "[{\"iface\":\"vmbr0\"}]");
    ProxmoxApiClient client =
        new ProxmoxApiClient(
            server.baseUrl(), Map.of("apiToken", "root@pam!muxon=token-secret-abc"));

    JsonNode data = client.get("/nodes/pve1/network");

    assertTrue(data.isArray());
    MockPveServer.RecordedRequest request = server.lastRequest("GET", "/api2/json/nodes/pve1/network");
    assertEquals(
        "PVEAPIToken=root@pam!muxon=token-secret-abc", request.headers().get("Authorization"));
  }

  @Test
  void bareTokenValueGainsPveApiTokenPrefix() {
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\"}");
    ProxmoxApiClient client =
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "root@pam!muxon=tok123"));

    client.get("/version");

    assertEquals(
        "PVEAPIToken=root@pam!muxon=tok123",
        server.lastRequest("GET", "/api2/json/version").headers().get("Authorization"));
  }

  @Test
  void tokenModePrefersTokenOverPassword() {
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\"}");
    ProxmoxApiClient client =
        new ProxmoxApiClient(
            server.baseUrl(),
            Map.of("apiToken", "root@pam!muxon=tok", "username", "root", "password", "pw"));

    client.get("/version");

    assertEquals(ProxmoxApiClient.AuthMode.API_TOKEN, client.authMode());
    assertEquals(0, server.countRequests("POST", "/api2/json/access/ticket"));
  }

  @Test
  void ticketFlowAuthenticatesOnceAndSendsCookieAndCsrf() {
    server.enqueue(
        "POST",
        "/api2/json/access/ticket",
        200,
        "{\"data\":{\"ticket\":\"PVE:ticket-1\",\"CSRFPreventionToken\":\"csrf-1\"}}");
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\"}");
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\"}");
    ProxmoxApiClient client =
        new ProxmoxApiClient(
            server.baseUrl(), Map.of("username", "root@pam", "password", "hunter2"));

    client.get("/version");
    client.get("/version");

    assertEquals(1, server.countRequests("POST", "/api2/json/access/ticket"));
    MockPveServer.RecordedRequest request = server.lastRequest("GET", "/api2/json/version");
    assertTrue(request.headers().get("Cookie").contains("PVEAuthCookie=PVE:ticket-1"));
    assertEquals("csrf-1", request.headers().get("CSRFPreventionToken"));
    MockPveServer.RecordedRequest ticketRequest =
        server.lastRequest("POST", "/api2/json/access/ticket");
    assertTrue(ticketRequest.body().contains("username=root%40pam"));
    assertTrue(client.hasCachedTicket());
  }

  @Test
  void expiredTicketReauthenticatesAndRetriesOnce() {
    server.enqueue(
        "POST",
        "/api2/json/access/ticket",
        200,
        "{\"data\":{\"ticket\":\"PVE:old\",\"CSRFPreventionToken\":\"csrf-old\"}}");
    server.enqueue("GET", "/api2/json/version", 401, "{\"errors\":{}}");
    server.enqueue(
        "POST",
        "/api2/json/access/ticket",
        200,
        "{\"data\":{\"ticket\":\"PVE:new\",\"CSRFPreventionToken\":\"csrf-new\"}}");
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\"}");
    ProxmoxApiClient client =
        new ProxmoxApiClient(server.baseUrl(), Map.of("username", "root", "password", "pw"));

    JsonNode data = client.get("/version");

    assertEquals("8.2.4", data.path("version").asText());
    assertEquals(2, server.countRequests("POST", "/api2/json/access/ticket"));
  }

  @Test
  void statusCodesMapToKindsAndRetryability() {
    assertKind(400, ProxmoxApiException.Kind.INVALID_REQUEST, false);
    assertKind(403, ProxmoxApiException.Kind.FORBIDDEN, false);
    assertKind(404, ProxmoxApiException.Kind.NOT_FOUND, false);
    assertKind(409, ProxmoxApiException.Kind.CONFLICT, false);
    assertKind(500, ProxmoxApiException.Kind.SERVER_ERROR, true);
    assertKind(503, ProxmoxApiException.Kind.SERVER_ERROR, true);
  }

  private void assertKind(
      int status, ProxmoxApiException.Kind kind, boolean retryable) {
    try (MockPveServer local = new MockPveServer()) {
      local.enqueue("GET", "/api2/json/version", status, "{\"errors\":{\"_\":\"boom\"}}");
      ProxmoxApiClient client =
          new ProxmoxApiClient(local.baseUrl(), Map.of("apiToken", "root@pam!t=s"));
      ProxmoxApiException e =
          assertThrows(ProxmoxApiException.class, () -> client.get("/version"));
      assertEquals(kind, e.kind());
      assertEquals(retryable, e.retryable());
      assertEquals(status, e.httpStatus());
    }
  }

  @Test
  void errorBodiesAreRedactedAndTruncated() {
    String longBody = "{\"errors\":\"" + "x".repeat(500) + " PVE:leaked-ticket-value\"}";
    server.enqueue("GET", "/api2/json/version", 500, longBody);
    ProxmoxApiClient client =
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"));

    ProxmoxApiException e =
        assertThrows(ProxmoxApiException.class, () -> client.get("/version"));

    assertFalse(e.getMessage().contains("leaked-ticket-value"));
    assertTrue(e.getMessage().length() < 600);
  }

  @Test
  void redactStripsAllSecretShapes() {
    String dirty =
        "login password=s3cret-pw failed; header PVEAPIToken=root@pam!id=topsecret;"
            + " cookie PVE:AbC123+/=; body \"CSRFPreventionToken\": \"csrf-hidden\" end";
    String clean = ProxmoxApiClient.redact(dirty);

    assertFalse(clean.contains("s3cret-pw"));
    assertFalse(clean.contains("topsecret"));
    assertFalse(clean.contains("AbC123"));
    assertFalse(clean.contains("csrf-hidden"));
  }

  @Test
  void missingEnvelopeAndNonJsonFailClosed() {
    server.enqueue("GET", "/api2/json/version", 200, "{\"unexpected\":1}");
    server.enqueue("GET", "/api2/json/nodes", 200, "not json at all");
    ProxmoxApiClient client =
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"));

    assertThrows(ProxmoxApiException.class, () -> client.get("/version"));
    assertThrows(ProxmoxApiException.class, () -> client.get("/nodes"));
  }

  @Test
  void slowServerSurfacesRetryableTimeout() {
    try (MockPveServer slow = new MockPveServer()) {
      slow.enqueueDelayed("GET", "/api2/json/version", 200, "{\"data\":{}}", 5_000);
      ProxmoxApiClient client =
          new ProxmoxApiClient(
              slow.baseUrl(), Map.of("apiToken", "t"), Duration.ofMillis(150));

      ProxmoxApiException e =
          assertThrows(ProxmoxApiException.class, () -> client.get("/version"));
      assertEquals(ProxmoxApiException.Kind.TIMEOUT, e.kind());
      assertTrue(e.retryable());
    }
  }

  @Test
  void upidSegmentsAreEncoded() {
    assertEquals("UPID%3Apve1%3A0001%3A2F%3Aqmcreate%3A100%3Aroot%40pam%3A", ProxmoxApiClient.encodeSegment("UPID:pve1:0001:2F:qmcreate:100:root@pam:"));
  }

  @Test
  void missingCredentialsFailFast() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProxmoxApiClient(server.baseUrl(), Map.of("username", "root")));
    assertThrows(
        IllegalArgumentException.class, () -> new ProxmoxApiClient("  ", Map.of("apiToken", "t")));
  }
}
