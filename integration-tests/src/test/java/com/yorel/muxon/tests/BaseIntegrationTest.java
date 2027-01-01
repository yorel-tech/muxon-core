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
package com.yorel.muxon.tests;

import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.Container;

public abstract class BaseIntegrationTest {

  private static final int CURL_HOST_NOT_FOUND = 6;

  protected static String accessToken;
  protected static String baseUrl;
  protected static MuxonEnvironment environment;

  @BeforeAll
  public static void setupBase() throws Exception {
    environment = MuxonEnvironment.getInstance();
    environment.startInfrastructure();
    baseUrl = environment.getCoreServicesUrl();
    RestAssured.baseURI = baseUrl;
  }

  /**
   * Get access token for the given username and password
   *
   * @param username the username to authenticate
   * @param password the password to use
   * @return the access token
   */
  protected static String getAccessToken(String username, String password) {
    return requestToken(
        "muxon-dev",
        "grant_type=" + RestConstants.GRANT_TYPE,
        "client_id=" + RestConstants.CLIENT_ID,
        "username=" + username,
        "password=" + password);
  }

  /**
   * Request a token from Keycloak, for any realm and grant type.
   *
   * @param realm the realm to sign in to
   * @param form the form fields as {@code name=value}
   * @return the access token
   */
  protected static String requestToken(String realm, String... form) {
    List<String> args = new ArrayList<>();
    for (String field : form) {
      args.add("--data-urlencode");
      args.add(field);
    }
    args.add("/realms/" + realm + "/protocol/openid-connect/token");
    String token = JsonPath.from(keycloak(args.toArray(String[]::new))).getString("access_token");
    if (token == null) {
      throw new IllegalStateException("Keycloak issued no token for realm " + realm);
    }
    return token;
  }

  /**
   * Call again while the result is one to retry, at most {@code attempts} times.
   *
   * @return the last result, also when it is still one to retry
   */
  static <T> T retryWhile(Predicate<T> retry, Callable<T> call, int attempts, Duration pause)
      throws Exception {
    T result = call.call();
    for (int attempt = 1; attempt < attempts && retry.test(result); attempt++) {
      Thread.sleep(pause);
      result = call.call();
    }
    return result;
  }

  /**
   * Call Keycloak from inside the core-services container, so that the issuer in the tokens is the
   * address core-services knows.
   *
   * @param args curl arguments, ending with the path
   * @return the response body
   */
  protected static String keycloak(String... args) {
    List<String> command = new ArrayList<>(List.of("curl", "-sS", "--fail-with-body"));
    command.addAll(Arrays.asList(args).subList(0, args.length - 1));
    command.add("http://keycloak:8085" + args[args.length - 1]);

    Container.ExecResult result;
    try {
      // The name service of the containers sometimes gives no answer for a moment. Nothing has been
      // sent then, so asking again is safe.
      result =
          retryWhile(
              r -> r.getExitCode() == CURL_HOST_NOT_FOUND,
              () -> environment.getCoreServices().execInContainer(command.toArray(String[]::new)),
              10,
              Duration.ofSeconds(3));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
    if (result.getExitCode() != 0) {
      throw new RuntimeException(
          "Keycloak request failed: " + result.getStderr() + result.getStdout());
    }
    return result.getStdout();
  }

  /**
   * Get access token using default admin credentials
   *
   * @return the access token
   */
  protected static String getAccessToken() {
    return getAccessToken(RestConstants.DEFAULT_USERNAME, RestConstants.DEFAULT_PASSWORD);
  }

  /**
   * Assert that the response has the expected status code, printing the response body on failure.
   *
   * @param response the response to check
   * @param expectedStatusCode the expected status code
   */
  protected static void assertStatusCode(Response response, int expectedStatusCode) {
    try {
      response.then().statusCode(expectedStatusCode);
    } catch (AssertionError e) {
      System.err.println("Server error response: " + response.getBody().asString());
      throw e;
    }
  }
}
