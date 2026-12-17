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
package com.yorel.muxon.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.auth.HandlerMappingScanner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;

class PublicEndpointRequestMatcherTest {

  private static GenericApplicationContext context;
  private static PublicEndpointRequestMatcher matcher;

  @BeforeAll
  static void setUp() {
    context = HandlerMappingScanner.context("com.yorel.muxon");
    context.refresh();
    matcher = new PublicEndpointRequestMatcher(context);
  }

  @AfterAll
  static void tearDown() {
    context.close();
  }

  private static boolean matches(String method, String uri) {
    return matcher.matches(new MockHttpServletRequest(method, uri));
  }

  @Test
  void statusInfoAndHealthAreReachableWithoutToken() {
    assertTrue(matches("GET", "/api/v1/status"));
    assertTrue(matches("GET", "/api/v1/info"));
    assertTrue(matches("GET", "/healthz"));
  }

  @Test
  void otherEndpointsAndMethodsRequireAuthentication() {
    assertFalse(matches("PUT", "/api/v1/status/ready"));
    assertFalse(matches("POST", "/api/v1/status"));
    assertFalse(matches("GET", "/api/v1/datacenters"));
    assertFalse(matches("GET", "/api/v1/me/capabilities"));
    assertFalse(matches("GET", "/api/v1/statusx"));
  }

  @Test
  void contextPathIsStripped() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/muxon/api/v1/info");
    request.setContextPath("/muxon");
    assertTrue(matcher.matches(request));
  }
}
