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

import com.yorel.muxon.services.model.OidcUserInfo;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class OidcUserService {

  private static final String SERVICE_ACCOUNT_PREFIX = "service-account-";

  private final RestTemplate restTemplate;
  private final ObjectMapper objectMapper;

  public OidcUserService(RestTemplate restTemplate, ObjectMapper objectMapper) {
    this.restTemplate = restTemplate;
    this.objectMapper = objectMapper;
  }

  /** One page of the users that match {@code search}, or of all users when it is empty. */
  public List<OidcUserInfo> getUsers(
      String issuerUri, String clientId, String clientSecret, String search, int first, int max) {
    String accessToken = getAccessToken(issuerUri, clientId, clientSecret);
    String url =
        usersUrl(issuerUri)
            + "?first="
            + first
            + "&max="
            + max
            + (hasText(search) ? "&search={s}" : "");

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(accessToken);
    HttpEntity<?> entity = new HttpEntity<>(headers);

    ResponseEntity<String> response =
        hasText(search)
            ? restTemplate.exchange(url, HttpMethod.GET, entity, String.class, search)
            : restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
    try {
      JsonNode users = objectMapper.readTree(response.getBody());
      List<OidcUserInfo> userInfos = new ArrayList<>();
      for (JsonNode user : users) {
        OidcUserInfo info = new OidcUserInfo();
        info.setSub(user.get("id").asText());
        info.setPreferredUsername(user.get("username").asText());
        info.setEmail(user.get("email") != null ? user.get("email").asText() : null);
        info.setName(
            user.get("firstName") != null && user.get("lastName") != null
                ? user.get("firstName").asText() + " " + user.get("lastName").asText()
                : null);
        userInfos.add(info);
      }
      return userInfos;
    } catch (JacksonException e) {
      throw new RuntimeException("Failed to parse users", e);
    }
  }

  /** How many users {@link #getUsers} can page through. */
  public int countUsers(String issuerUri, String clientId, String clientSecret, String search) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(getAccessToken(issuerUri, clientId, clientSecret));
    HttpEntity<?> entity = new HttpEntity<>(headers);
    String url = usersUrl(issuerUri) + "/count" + (hasText(search) ? "?search={s}" : "");
    ResponseEntity<String> response =
        hasText(search)
            ? restTemplate.exchange(url, HttpMethod.GET, entity, String.class, search)
            : restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
    return Integer.parseInt(response.getBody().trim());
  }

  private String usersUrl(String issuerUri) {
    String realm = extractRealm(issuerUri);
    return issuerUri.replace("/realms/" + realm, "/admin/realms/" + realm + "/users");
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  public OidcUserInfo getUserByName(
      String name, String issuerUri, String clientId, String clientSecret) {
    String accessToken = getAccessToken(issuerUri, clientId, clientSecret);
    String realm = extractRealm(issuerUri);
    String url =
        issuerUri.replace("/realms/" + realm, "/admin/realms/" + realm + "/users?username=" + name);

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(accessToken);
    HttpEntity<?> entity = new HttpEntity<>(headers);

    ResponseEntity<String> response =
        restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
    try {
      JsonNode users = objectMapper.readTree(response.getBody());
      if (users.isArray() && users.size() > 0) {
        JsonNode user = users.get(0);
        OidcUserInfo info = new OidcUserInfo();
        info.setSub(user.get("id").asText());
        info.setPreferredUsername(user.get("username").asText());
        info.setEmail(user.get("email") != null ? user.get("email").asText() : null);
        info.setName(
            user.get("firstName") != null && user.get("lastName") != null
                ? user.get("firstName").asText() + " " + user.get("lastName").asText()
                : null);
        return info;
      }
      return null;
    } catch (JacksonException e) {
      throw new RuntimeException("Failed to parse user", e);
    }
  }

  /** True for the account Keycloak creates for a client that has service accounts enabled. */
  public static boolean isServiceAccountUsername(String username) {
    return username != null && username.startsWith(SERVICE_ACCOUNT_PREFIX);
  }

  /** Finds the service account of a client, or null if the client has none. */
  public OidcUserInfo getServiceAccount(
      String serviceClientId, String issuerUri, String clientId, String clientSecret) {
    String username = SERVICE_ACCOUNT_PREFIX + serviceClientId;
    String realm = extractRealm(issuerUri);
    // Keycloak leaves service accounts out of user lists, but returns them for an exact username.
    String url =
        issuerUri.replace("/realms/" + realm, "/admin/realms/" + realm + "/users")
            + "?username={username}&exact=true";

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(getAccessToken(issuerUri, clientId, clientSecret));

    ResponseEntity<String> response =
        restTemplate.exchange(
            url, HttpMethod.GET, new HttpEntity<>(headers), String.class, username);
    try {
      for (JsonNode user : objectMapper.readTree(response.getBody())) {
        // Keycloak stores usernames in lower case.
        if (username.equalsIgnoreCase(user.get("username").asText())) {
          OidcUserInfo info = new OidcUserInfo();
          info.setSub(user.get("id").asText());
          info.setPreferredUsername(user.get("username").asText());
          return info;
        }
      }
      return null;
    } catch (JacksonException e) {
      throw new RuntimeException("Failed to parse service account", e);
    }
  }

  public OidcUserInfo getUserByExternalId(
      String externalId, String issuerUri, String clientId, String clientSecret) {
    // Assuming externalId is the Keycloak user id
    String accessToken = getAccessToken(issuerUri, clientId, clientSecret);
    String realm = extractRealm(issuerUri);
    String url =
        issuerUri.replace("/realms/" + realm, "/admin/realms/" + realm + "/users/" + externalId);

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(accessToken);
    HttpEntity<?> entity = new HttpEntity<>(headers);

    ResponseEntity<String> response;
    try {
      response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
    } catch (HttpClientErrorException.NotFound e) {
      return null;
    }
    try {
      JsonNode user = objectMapper.readTree(response.getBody());
      OidcUserInfo info = new OidcUserInfo();
      info.setSub(user.get("id").asText());
      info.setPreferredUsername(user.get("username").asText());
      info.setEmail(user.get("email") != null ? user.get("email").asText() : null);
      info.setName(
          user.get("firstName") != null && user.get("lastName") != null
              ? user.get("firstName").asText() + " " + user.get("lastName").asText()
              : null);
      info.setEnabled(user.get("enabled") == null || user.get("enabled").asBoolean());
      return info;
    } catch (JacksonException e) {
      throw new RuntimeException("Failed to parse user", e);
    }
  }

  private String getAccessToken(String issuerUri, String clientId, String clientSecret) {
    String tokenUrl = issuerUri + "/protocol/openid-connect/token";

    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

    MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
    params.add("grant_type", "client_credentials");
    params.add("client_id", clientId);
    params.add("client_secret", clientSecret);

    HttpEntity<MultiValueMap<String, String>> request = new HttpEntity<>(params, headers);

    try {
      ResponseEntity<String> response = restTemplate.postForEntity(tokenUrl, request, String.class);
      try {
        JsonNode json = objectMapper.readTree(response.getBody());
        return json.get("access_token").asText();
      } catch (JacksonException e) {
        throw new RuntimeException("Failed to parse token response", e);
      }
    } catch (HttpClientErrorException e) {
      if (e.getStatusCode() == HttpStatus.UNAUTHORIZED) {
        throw new RuntimeException(
            "Failed to authenticate with Keycloak. Please verify that the client credentials"
                + " (client_id and client_secret) are correctly configured in the identity provider"
                + " settings. The client should have 'Service Accounts Enabled' and appropriate"
                + " roles assigned.",
            e);
      } else if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new RuntimeException(
            "Keycloak token endpoint not found at: "
                + tokenUrl
                + ". Please verify the issuer URI is correct.",
            e);
      } else {
        throw new RuntimeException(
            "Failed to obtain access token from Keycloak. HTTP "
                + e.getStatusCode()
                + ": "
                + e.getResponseBodyAsString(),
            e);
      }
    }
  }

  private String extractRealm(String issuerUri) {
    // issuerUri is http://localhost:8085/realms/muxon-dev
    String[] parts = issuerUri.split("/realms/");
    return parts[1];
  }
}
