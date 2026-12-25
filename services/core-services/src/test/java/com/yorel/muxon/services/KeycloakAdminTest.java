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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class KeycloakAdminTest {

  private static final String ISSUER = "http://keycloak:8085/realms/muxon";
  private static final String ADMIN = "http://keycloak:8085/admin/realms/muxon";

  private final IdentityProviderRepository providers = mock(IdentityProviderRepository.class);
  private final RestTemplate restTemplate = new RestTemplate();
  private final OidcMetadata metadata = new OidcMetadata();
  private final OidcIdentityProviderEntity provider = new OidcIdentityProviderEntity();
  private MockRestServiceServer server;
  private KeycloakAdmin admin;

  @BeforeAll
  static void key() {
    EncryptionUtil.setKey(Base64.getEncoder().encodeToString(new byte[32]));
  }

  @BeforeEach
  void setUp() {
    metadata.setIssuerUri(ISSUER);
    metadata.setClientId("muxon-api");
    metadata.setClientSecret(EncryptionUtil.encrypt("secret"));
    provider.setOidcMetadata(metadata);
    when(providers.findSystemProvider()).thenReturn(List.of(provider));
    server = MockRestServiceServer.bindTo(restTemplate).build();
    admin = new KeycloakAdmin(providers, new ObjectMapper(), restTemplate);
  }

  private void expectToken(ExpectedCount count) {
    server
        .expect(count, requestTo(ISSUER + "/protocol/openid-connect/token"))
        .andRespond(
            withSuccess(
                "{\"access_token\": \"t\", \"expires_in\": 300}", MediaType.APPLICATION_JSON));
  }

  @Test
  void callsTheRealmsAdminApiWithOneTokenAndEncodedValues() {
    expectToken(ExpectedCount.once());
    server
        .expect(
            ExpectedCount.twice(), requestTo(URI.create(ADMIN + "/users?search=a%26b%3D%7Bc%7D")))
        .andExpect(header("Authorization", "Bearer t"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

    admin.get(Map.of("search", "a&b={c}"), "users");
    admin.get(Map.of("search", "a&b={c}"), "users");

    server.verify();
  }

  @Test
  void aPathSegmentCannotReachAnotherResource() {
    expectToken(ExpectedCount.once());
    server
        .expect(requestTo(URI.create(ADMIN + "/group-by-path/a%2F..%2Fusers")))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    admin.get(Map.of(), "group-by-path", "a/../users");

    server.verify();
  }

  @Test
  void createReturnsTheNewId() {
    expectToken(ExpectedCount.once());
    server
        .expect(requestTo(ADMIN + "/users"))
        .andExpect(method(HttpMethod.POST))
        .andRespond(withStatus(HttpStatus.CREATED).location(URI.create(ADMIN + "/users/new-id")));

    assertEquals("new-id", admin.create(Map.of("username", "a"), "users"));
  }

  @Test
  void missingRolesAreExplained() {
    expectToken(ExpectedCount.once());
    server.expect(requestTo(ADMIN + "/users")).andRespond(withStatus(HttpStatus.FORBIDDEN));

    ResponseStatusException e =
        assertThrows(ResponseStatusException.class, () -> admin.get(Map.of(), "users"));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertTrue(e.getReason().contains("manage-users"));
  }

  @Test
  void keycloaksOwnReasonIsPassedOn() {
    expectToken(ExpectedCount.once());
    server
        .expect(requestTo(ADMIN + "/users"))
        .andRespond(
            withStatus(HttpStatus.CONFLICT)
                .body("{\"errorMessage\": \"User exists with same email\"}"));

    ResponseStatusException e =
        assertThrows(ResponseStatusException.class, () -> admin.create(Map.of(), "users"));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
    assertEquals("User exists with same email", e.getReason());
  }

  @Test
  void aProviderThatIsNotKeycloakIsRefused() {
    metadata.setIssuerUri("https://login.example.com/tenant");
    provider.setOidcMetadata(metadata);

    ResponseStatusException e =
        assertThrows(ResponseStatusException.class, () -> admin.get(Map.of(), "users"));

    assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
  }
}
