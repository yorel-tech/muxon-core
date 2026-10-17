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

import com.yorel.muxon.providers.proxmox.ProxmoxCompatibility.ProxmoxVersion;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxCompatibilityTest {

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  @Test
  void parsesFullAndShortVersions() {
    ProxmoxVersion full = ProxmoxVersion.parse("8.2.4");
    assertEquals(8, full.major());
    assertEquals(2, full.minor());
    assertEquals(4, full.patch());

    ProxmoxVersion shortVersion = ProxmoxVersion.parse("8.4");
    assertEquals(0, shortVersion.patch());
  }

  @Test
  void rejectsMalformedVersions() {
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse(null));
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse("  "));
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse("8"));
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse("8.2.4.5"));
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse("eight.two"));
    assertThrows(IllegalArgumentException.class, () -> ProxmoxVersion.parse("8.-1"));
  }

  @Test
  void minimumIsPveEight() {
    assertFalse(ProxmoxVersion.parse("7.4.3").meetsMinimum());
    assertTrue(ProxmoxVersion.parse("8.0.0").meetsMinimum());
    assertTrue(ProxmoxVersion.parse("8.2.4").meetsMinimum());
    assertTrue(ProxmoxVersion.parse("9.0.0").meetsMinimum());
  }

  @Test
  void requireMinimumAcceptsSupportedClusters() {
    server.enqueueGet("/api2/json/version", "{\"version\":\"8.2.4\",\"release\":\"8\"}");

    ProxmoxVersion version =
        ProxmoxCompatibility.requireMinimum(
            new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")));

    assertEquals("8.2.4", version.toString());
  }

  @Test
  void requireMinimumFailsClosedBelowMinimum() {
    server.enqueueGet("/api2/json/version", "{\"version\":\"7.4.3\"}");

    ProxmoxApiException e =
        assertThrows(
            ProxmoxApiException.class,
            () ->
                ProxmoxCompatibility.requireMinimum(
                    new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"))));

    assertEquals(ProxmoxApiException.Kind.INVALID_REQUEST, e.kind());
    assertFalse(e.retryable());
    assertTrue(e.getMessage().contains("7.4.3"));
  }

  @Test
  void requireMinimumFailsClosedOnMissingVersion() {
    server.enqueueGet("/api2/json/version", "{\"release\":\"8\"}");

    assertThrows(
        ProxmoxApiException.class,
        () ->
            ProxmoxCompatibility.requireMinimum(
                new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t"))));
  }
}
