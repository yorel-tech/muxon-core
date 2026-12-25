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

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.IdentityProviderEntity;
import com.yorel.muxon.db.model.IdentityProviderProtocol;
import com.yorel.muxon.db.model.OidcIdentityProviderEntity;
import com.yorel.muxon.db.model.OidcMetadata;
import com.yorel.muxon.db.repository.IdentityProviderRepository;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Admin REST API of the Keycloak realm Muxon signs people in with, called as the service
 * account of Muxon's own client. Paths are given as segments below {@code /admin/realms/{realm}}.
 */
@Component
public class KeycloakAdmin {

  private static final String REALMS = "/realms/";

  private final IdentityProviderRepository identityProviders;
  private final ObjectMapper objectMapper;
  private final RestTemplate restTemplate;

  private record Target(String issuer, String clientId, String clientSecret) {}

  private record Token(Target target, String value, Instant useUntil) {}

  private volatile Token token;

  @Autowired
  public KeycloakAdmin(IdentityProviderRepository identityProviders, ObjectMapper objectMapper) {
    this(identityProviders, objectMapper, timedRestTemplate());
  }

  KeycloakAdmin(
      IdentityProviderRepository identityProviders,
      ObjectMapper objectMapper,
      RestTemplate restTemplate) {
    this.identityProviders = identityProviders;
    this.objectMapper = objectMapper;
    this.restTemplate = restTemplate;
  }

  private static RestTemplate timedRestTemplate() {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout(Duration.ofSeconds(5));
    factory.setReadTimeout(Duration.ofSeconds(60));
    return new RestTemplate(factory);
  }

  public JsonNode get(Map<String, ?> query, String... path) {
    return read(exchange(HttpMethod.GET, query, null, path).getBody());
  }

  /** Creates a resource and returns the ID Keycloak gave it. */
  public String create(Object body, String... path) {
    URI location = exchange(HttpMethod.POST, Map.of(), body, path).getHeaders().getLocation();
    if (location == null) {
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "The identity provider did not say what it created");
    }
    String text = location.getPath();
    return text.substring(text.lastIndexOf('/') + 1);
  }

  public void post(Map<String, ?> query, Object body, String... path) {
    exchange(HttpMethod.POST, query, body, path);
  }

  public void put(Object body, String... path) {
    exchange(HttpMethod.PUT, Map.of(), body, path);
  }

  public void delete(String... path) {
    exchange(HttpMethod.DELETE, Map.of(), null, path);
  }

  private ResponseEntity<String> exchange(
      HttpMethod method, Map<String, ?> query, Object body, String... path) {
    Target target = target();
    UriComponentsBuilder uri =
        UriComponentsBuilder.fromUriString(target.issuer().replace(REALMS, "/admin" + REALMS))
            .pathSegment(path);
    Map<String, Object> variables = new LinkedHashMap<>();
    query.forEach(
        (name, value) -> {
          uri.queryParam(name, "{" + name + "}");
          variables.put(name, value);
        });
    URI url = uri.encode().buildAndExpand(variables).toUri();

    try {
      HttpHeaders headers = new HttpHeaders();
      headers.setBearerAuth(accessToken(target));
      if (body != null) {
        headers.setContentType(MediaType.APPLICATION_JSON);
      }
      HttpEntity<String> request =
          new HttpEntity<>(body == null ? null : objectMapper.writeValueAsString(body), headers);
      return restTemplate.exchange(url, method, request, String.class);
    } catch (HttpStatusCodeException e) {
      throw failure(e);
    } catch (ResourceAccessException e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "The identity provider cannot be reached", e);
    }
  }

  private Target target() {
    List<IdentityProviderEntity> providers = identityProviders.findSystemProvider();
    if (providers.isEmpty()) {
      providers = identityProviders.findByProtocol(IdentityProviderProtocol.OIDC);
    }
    OidcMetadata metadata =
        providers.stream()
            .filter(OidcIdentityProviderEntity.class::isInstance)
            .map(p -> ((OidcIdentityProviderEntity) p).getOidcMetadata())
            .findFirst()
            .orElse(null);
    if (metadata == null
        || metadata.getClientId() == null
        || metadata.getClientSecret() == null
        || metadata.resolveServerIssuerUri() == null
        || !metadata.resolveServerIssuerUri().contains(REALMS)) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "Managing accounts needs a Keycloak identity provider with a client ID and secret");
    }
    return new Target(
        metadata.resolveServerIssuerUri(), metadata.getClientId(), metadata.getClientSecret());
  }

  private String accessToken(Target target) {
    Token cached = token;
    if (cached != null
        && cached.target().equals(target)
        && Instant.now().isBefore(cached.useUntil())) {
      return cached.value();
    }
    MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
    form.add("grant_type", "client_credentials");
    form.add("client_id", target.clientId());
    form.add("client_secret", EncryptionUtil.decrypt(target.clientSecret()));
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
    JsonNode response =
        read(
            restTemplate
                .postForEntity(
                    target.issuer() + "/protocol/openid-connect/token",
                    new HttpEntity<>(form, headers),
                    String.class)
                .getBody());
    String value = response.path("access_token").asString();
    long lifetime = response.path("expires_in").asLong(60);
    token = new Token(target, value, Instant.now().plusSeconds(Math.max(0, lifetime - 30)));
    return value;
  }

  private JsonNode read(String body) {
    try {
      return body == null || body.isBlank()
          ? objectMapper.createObjectNode()
          : objectMapper.readTree(body);
    } catch (JacksonException e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "The identity provider sent an unreadable answer", e);
    }
  }

  private ResponseStatusException failure(HttpStatusCodeException e) {
    int status = e.getStatusCode().value();
    String detail = detail(e.getResponseBodyAsString());
    if (status == 401 || status == 403) {
      // The client may have been given more roles since the token was issued.
      token = null;
      return new ResponseStatusException(
          HttpStatus.CONFLICT,
          "The identity provider did not allow this. Muxon's client needs the realm-management"
              + " roles view-users, manage-users, query-groups, view-realm and manage-realm.",
          e);
    }
    HttpStatus result =
        switch (status) {
          case 400 -> HttpStatus.BAD_REQUEST;
          case 404 -> HttpStatus.NOT_FOUND;
          case 409 -> HttpStatus.CONFLICT;
          default -> HttpStatus.BAD_GATEWAY;
        };
    return new ResponseStatusException(result, detail, e);
  }

  private String detail(String body) {
    try {
      JsonNode json = objectMapper.readTree(body);
      for (String field : List.of("errorMessage", "error_description", "error")) {
        String text = json.path(field).asString("");
        if (!text.isBlank()) {
          return text;
        }
      }
    } catch (JacksonException e) {
      // Not JSON: fall through to the general message.
    }
    return "The identity provider refused the request";
  }
}
