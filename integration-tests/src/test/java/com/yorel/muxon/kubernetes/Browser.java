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

import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Signs in to the web console the way a browser does, and calls the API with the token. The test of
 * three servers in muxon-enterprise uses it too.
 */
public final class Browser {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern FORM = Pattern.compile("action=\"([^\"]+)\"");

  private final String url;
  private final HttpClient client;
  private final Duration patience;
  private volatile String token;

  /**
   * @param authority the only certificate authority that this browser trusts, in PEM
   */
  Browser(String url, byte[] authority) throws Exception {
    this(url, authority, Duration.ofSeconds(30));
  }

  /**
   * @param patience how long it waits for an answer
   */
  public Browser(String url, byte[] authority, Duration patience) throws Exception {
    this.url = url;
    this.patience = patience;
    KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
    trusted.load(null);
    trusted.setCertificateEntry(
        "muxon",
        CertificateFactory.getInstance("X.509")
            .generateCertificate(new ByteArrayInputStream(authority)));
    TrustManagerFactory trust =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(trusted);
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(null, trust.getTrustManagers(), null);
    client =
        HttpClient.newBuilder()
            .sslContext(tls)
            // One connection for each request, as from many users.
            .version(HttpClient.Version.HTTP_1_1)
            .cookieHandler(new CookieManager())
            .connectTimeout(Duration.ofSeconds(5))
            .build();
  }

  /** Signs in with a first password, sets another one, and keeps the token. */
  public void signInFirstTime(String user, String password, String newPassword) throws Exception {
    signIn(user, password, Map.of("password-new", newPassword, "password-confirm", newPassword));
  }

  /** Signs in and keeps the token. */
  public void signIn(String user, String password) throws Exception {
    signIn(user, password, null);
  }

  private void signIn(String user, String password, Map<String, String> newPassword)
      throws Exception {
    JsonNode settings = JSON.readTree(get("/api/oidc-config").body());
    String verifier = "a-verifier-that-is-long-enough-for-the-proof-key-exchange";
    String challenge =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    String oidc = settings.get("authority").asString() + "/protocol/openid-connect";
    String callback = settings.get("redirectUri").asString();
    String client = settings.get("clientId").asString();
    HttpResponse<String> page =
        send(
            HttpRequest.newBuilder(
                URI.create(
                    oidc
                        + "/auth?"
                        + form(
                            Map.of(
                                "client_id",
                                client,
                                "redirect_uri",
                                callback,
                                "response_type",
                                "code",
                                "scope",
                                "openid",
                                "code_challenge",
                                challenge,
                                "code_challenge_method",
                                "S256")))));
    page = submit(page, Map.of("username", user, "password", password));
    if (newPassword != null) {
      page = submit(page, newPassword);
    }
    String location = page.headers().firstValue("location").orElseThrow();
    assertTrue(location.startsWith(callback), location);
    Matcher code = Pattern.compile("[?&]code=([^&]+)").matcher(location);
    assertTrue(code.find(), location);
    HttpResponse<String> tokens =
        send(
            post(
                oidc + "/token",
                Map.of(
                    "grant_type",
                    "authorization_code",
                    "client_id",
                    client,
                    "redirect_uri",
                    callback,
                    "code",
                    URLDecoder.decode(code.group(1), StandardCharsets.UTF_8),
                    "code_verifier",
                    verifier)));
    assertEquals(200, tokens.statusCode(), tokens.body());
    token = JSON.readTree(tokens.body()).get("access_token").asString();
  }

  /** Fills in the form of a page, and follows redirects until the next page or the console. */
  private HttpResponse<String> submit(HttpResponse<String> page, Map<String, String> fields)
      throws Exception {
    Matcher action = FORM.matcher(page.body());
    assertTrue(action.find(), page.statusCode() + " " + page.body());
    HttpResponse<String> answer = send(post(action.group(1).replace("&amp;", "&"), fields));
    while (answer.statusCode() / 100 == 3
        && !answer.headers().firstValue("location").orElseThrow().contains("code=")) {
      answer =
          send(
              HttpRequest.newBuilder(
                  URI.create(answer.headers().firstValue("location").orElseThrow())));
    }
    return answer;
  }

  public HttpResponse<String> get(String path) throws Exception {
    return send(authorized(path));
  }

  /** The identity provider's ID of the person who is signed in. */
  public String userId() {
    String claims = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    return JSON.readTree(claims).get("sub").asString();
  }

  /** Calls the API and returns its answer. */
  public JsonNode api(String method, String path, Map<String, ?> body, int status)
      throws Exception {
    HttpResponse<String> answer =
        send(
            authorized("/api/v1" + path)
                .header("Content-Type", "application/json")
                .method(
                    method,
                    body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    assertEquals(status, answer.statusCode(), method + " " + path + ": " + answer.body());
    return JSON.readTree(answer.body());
  }

  private HttpRequest.Builder authorized(String path) {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url + path));
    return token == null ? request : request.header("Authorization", "Bearer " + token);
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.timeout(patience).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpRequest.Builder post(String address, Map<String, String> fields) {
    return HttpRequest.newBuilder(URI.create(address))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form(fields)));
  }

  private static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(
            field ->
                field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
  }
}
