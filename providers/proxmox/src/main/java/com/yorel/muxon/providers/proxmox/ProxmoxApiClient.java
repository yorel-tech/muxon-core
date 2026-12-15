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

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Minimal Proxmox VE REST transport backing the typed network/SDN/firewall administrators.
 *
 * <ul>
 *   <li><b>Auth:</b> API token ({@code apiToken} credential) preferred; falls back to
 *       username/password ticket flow with transparent re-authentication on 401.
 *   <li><b>Envelope:</b> unwraps the {@code {"data": ...}} envelope; surfaces redacted, truncated
 *       error bodies.
 *   <li><b>Deadlines:</b> every request carries a timeout ({@link #DEFAULT_REQUEST_TIMEOUT} unless
 *       overridden), so a hung PVE host fails fast with a retryable {@code TIMEOUT}.
 *   <li><b>Redaction:</b> all error text passes through {@link #redact(String)}; raw tickets, CSRF
 *       tokens, API-token secrets, and passwords never reach exceptions or logs.
 * </ul>
 *
 * <p>TLS verification is intentionally lenient toward self-signed cluster certificates, matching
 * {@code ProxmoxStorageUploader}. Token-scoped credentials remain the recommended posture.
 */
public final class ProxmoxApiClient {

  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final int MAX_ERROR_SNIPPET = 300;

  private static final Pattern PASSWORD_PARAM = Pattern.compile("(?i)(password=)[^&\\s\"}]*");
  private static final Pattern API_TOKEN_VALUE = Pattern.compile("(PVEAPIToken=)[^\\s\"}]*");
  private static final Pattern TICKET_VALUE = Pattern.compile("(PVE:[A-Za-z0-9+/=_-]+)");
  private static final Pattern CSRF_VALUE =
      Pattern.compile("(?i)(\"CSRFPreventionToken\"\\s*:\\s*\")[^\"]+");

  private final String endpoint;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();
  private final Duration requestTimeout;
  private final AuthMode authMode;
  private final String authorizationHeader;
  private final String username;
  private final String password;
  private final String realm;
  private final Object ticketLock = new Object();
  private volatile CachedTicket ticket;

  /** Credential mode resolved from the provider credential map. */
  public enum AuthMode {
    API_TOKEN,
    TICKET
  }

  private record CachedTicket(String ticket, String csrf) {}

  public ProxmoxApiClient(String endpoint, Map<String, String> credentials) {
    this(endpoint, credentials, DEFAULT_REQUEST_TIMEOUT);
  }

  public ProxmoxApiClient(
      String endpoint, Map<String, String> credentials, Duration requestTimeout) {
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalArgumentException("Proxmox endpoint is required");
    }
    if (credentials == null) {
      throw new IllegalArgumentException("Proxmox credentials are required");
    }
    this.endpoint =
        endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
    this.requestTimeout = requestTimeout == null ? DEFAULT_REQUEST_TIMEOUT : requestTimeout;
    String apiToken = blankToNull(credentials.get("apiToken"));
    if (apiToken != null) {
      this.authMode = AuthMode.API_TOKEN;
      this.authorizationHeader =
          apiToken.startsWith("PVEAPIToken=") ? apiToken : "PVEAPIToken=" + apiToken;
      this.username = null;
      this.password = null;
      this.realm = null;
    } else {
      this.authMode = AuthMode.TICKET;
      this.authorizationHeader = null;
      this.username = blankToNull(credentials.get("username"));
      this.password = blankToNull(credentials.get("password"));
      this.realm = blankToNull(credentials.get("realm"));
      if (username == null || password == null) {
        throw new IllegalArgumentException(
            "Proxmox credentials require apiToken or username/password");
      }
    }
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .sslContext(lenientSslContext())
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  public AuthMode authMode() {
    return authMode;
  }

  /** Base API URL ({@code <endpoint>/api2/json}), exposed for tests and diagnostics. */
  public String baseApiUrl() {
    return endpoint + "/api2/json";
  }

  public JsonNode get(String path) {
    return exchange("GET", path, null, true);
  }

  public JsonNode postForm(String path, Map<String, String> params) {
    Map<String, List<String>> multi = new LinkedHashMap<>();
    if (params != null) {
      params.forEach(
          (key, value) -> {
            if (value != null) {
              multi.put(key, List.of(value));
            }
          });
    }
    return postFormMulti(path, multi);
  }

  public JsonNode postFormMulti(String path, Map<String, List<String>> params) {
    return exchange("POST", path, encodeForm(params), true);
  }

  public JsonNode putForm(String path, Map<String, String> params) {
    Map<String, List<String>> multi = new LinkedHashMap<>();
    if (params != null) {
      params.forEach(
          (key, value) -> {
            if (value != null) {
              multi.put(key, List.of(value));
            }
          });
    }
    return putFormMulti(path, multi);
  }

  public JsonNode putFormMulti(String path, Map<String, List<String>> params) {
    return exchange("PUT", path, encodeForm(params), true);
  }

  public JsonNode delete(String path) {
    return exchange("DELETE", path, null, true);
  }

  private JsonNode exchange(String method, String path, String body, boolean allowReauth) {
    if (authMode == AuthMode.TICKET) {
      authenticate();
    }
    HttpRequest request = builderFor(method, path, body).build();
    HttpResponse<String> response = send(request, path);
    if (response.statusCode() == 401 && authMode == AuthMode.TICKET && allowReauth) {
      invalidateTicket();
      authenticate();
      response = send(builderFor(method, path, body).build(), path);
    }
    return unwrap(response, path);
  }

  private HttpRequest.Builder builderFor(String method, String path, String body) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder().uri(URI.create(baseApiUrl() + path)).timeout(requestTimeout);
    switch (method) {
      case "GET" -> builder.GET();
      case "DELETE" -> builder.DELETE();
      case "POST", "PUT" -> {
        String payload = body == null ? "" : body;
        builder
            .header("Content-Type", "application/x-www-form-urlencoded")
            .method(method, HttpRequest.BodyPublishers.ofString(payload));
      }
      default -> throw new IllegalArgumentException("Unsupported method: " + method);
    }
    if (authMode == AuthMode.API_TOKEN) {
      builder.header("Authorization", authorizationHeader);
    } else {
      CachedTicket current = ticket;
      if (current == null) {
        throw new IllegalStateException("Proxmox ticket missing after authentication");
      }
      builder.header("Cookie", "PVEAuthCookie=" + current.ticket());
      builder.header("CSRFPreventionToken", current.csrf());
    }
    return builder;
  }

  private void authenticate() {
    CachedTicket current = ticket;
    if (current != null) {
      return;
    }
    synchronized (ticketLock) {
      if (ticket != null) {
        return;
      }
      Map<String, List<String>> params = new LinkedHashMap<>();
      params.put("username", List.of(username));
      params.put("password", List.of(password));
      if (realm != null) {
        params.put("realm", List.of(realm));
      }
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(baseApiUrl() + "/access/ticket"))
              .timeout(requestTimeout)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(HttpRequest.BodyPublishers.ofString(encodeForm(params)))
              .build();
      HttpResponse<String> response = send(request, "/access/ticket");
      if (response.statusCode() == 401 || response.statusCode() == 403) {
        throw ProxmoxApiException.forStatus(
            response.statusCode(), redact(snippet(response.body())), "/access/ticket");
      }
      JsonNode data = unwrap(response, "/access/ticket");
      String ticketValue = data.path("ticket").asText(null);
      String csrfValue = data.path("CSRFPreventionToken").asText(null);
      if (ticketValue == null || csrfValue == null) {
        throw new ProxmoxApiException(
            ProxmoxApiException.Kind.AUTHENTICATION,
            response.statusCode(),
            "Proxmox ticket response missing ticket/CSRFPreventionToken");
      }
      ticket = new CachedTicket(ticketValue, csrfValue);
    }
  }

  private void invalidateTicket() {
    synchronized (ticketLock) {
      ticket = null;
    }
  }

  private HttpResponse<String> send(HttpRequest request, String path) {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (java.net.http.HttpTimeoutException e) {
      throw ProxmoxApiException.timeout(path, e);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw ProxmoxApiException.network(redact(e.getMessage()), e);
    }
  }

  private JsonNode unwrap(HttpResponse<String> response, String path) {
    int status = response.statusCode();
    if (status < 200 || status >= 300) {
      throw ProxmoxApiException.forStatus(status, redact(snippet(response.body())), path);
    }
    String body = response.body();
    if (body == null || body.isBlank()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR, status, "Proxmox API empty response for " + path);
    }
    JsonNode root;
    try {
      root = mapper.readTree(body);
    } catch (RuntimeException e) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR,
          status,
          "Proxmox API non-JSON response for " + path + ": " + redact(snippet(body)),
          e);
    }
    JsonNode data = root.path("data");
    if (data.isMissingNode()) {
      throw new ProxmoxApiException(
          ProxmoxApiException.Kind.SERVER_ERROR,
          status,
          "Proxmox API response missing data envelope for " + path);
    }
    return data;
  }

  private static String encodeForm(Map<String, List<String>> params) {
    if (params == null || params.isEmpty()) {
      return "";
    }
    StringJoiner joiner = new StringJoiner("&");
    params.forEach(
        (key, values) -> {
          if (values == null) {
            return;
          }
          for (String value : values) {
            if (value == null) {
              continue;
            }
            joiner.add(
                URLEncoder.encode(key, StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(value, StandardCharsets.UTF_8));
          }
        });
    return joiner.toString();
  }

  /** URL-encodes a single path segment (UPIDs contain colons and must not split the path). */
  public static String encodeSegment(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String snippet(String body) {
    if (body == null || body.isBlank()) {
      return "<empty>";
    }
    String compact = body.replaceAll("\\s+", " ").trim();
    return compact.length() > MAX_ERROR_SNIPPET
        ? compact.substring(0, MAX_ERROR_SNIPPET) + "..."
        : compact;
  }

  /**
   * Redacts passwords, API-token secrets, ticket values, and CSRF tokens from arbitrary text. Every
   * exception message in this package must pass through here before construction.
   */
  public static String redact(String message) {
    if (message == null || message.isBlank()) {
      return "Unknown error";
    }
    String redacted = PASSWORD_PARAM.matcher(message).replaceAll("$1***");
    redacted = API_TOKEN_VALUE.matcher(redacted).replaceAll("$1***");
    redacted = TICKET_VALUE.matcher(redacted).replaceAll("PVE:***");
    redacted = CSRF_VALUE.matcher(redacted).replaceAll("$1***\"");
    return redacted;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static SSLContext lenientSslContext() {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      TrustManager trustAll =
          new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          };
      context.init(null, new TrustManager[] {trustAll}, new SecureRandom());
      return context;
    } catch (Exception e) {
      throw new IllegalStateException("Unable to initialize Proxmox HTTP client", e);
    }
  }

  // Visible for tests: current cached ticket presence without exposing the secret itself.
  boolean hasCachedTicket() {
    return ticket != null;
  }
}
