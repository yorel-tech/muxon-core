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
package com.yorel.muxon.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/**
 * Fails when any core API handler lacks exactly one authorization marker or references an action
 * that is not in the permission registry.
 */
class AuthorizationMarkerConformanceTest {

  @Test
  void everyCoreApiHandlerHasExactlyOneKnownMarker() {
    Map<RequestMappingInfo, HandlerMethod> handlers = HandlerMappingScanner.scan("com.yorel.muxon");

    assertTrue(handlers.size() > 200, "expected to discover the core API handlers");
    List<String> violations =
        PermissionValidationListener.validate(handlers, PermissionRegistry.coreOnly());
    assertEquals(
        List.of(),
        violations,
        () ->
            violations.size()
                + " handler(s) violate the marker rule:\n"
                + String.join("\n", violations));
  }

  @Test
  void publicHandlersAreOnlyHealthInfoStatusAndPageCode() {
    List<String> publicPaths =
        HandlerMappingScanner.scan("com.yorel.muxon").entrySet().stream()
            .filter(e -> AuthorizationMarkers.isPublic(e.getValue()))
            .flatMap(e -> e.getKey().getPatternValues().stream())
            .sorted()
            .toList();

    assertEquals(
        List.of(
            "/api/v1/info",
            "/api/v1/status",
            "/api/v1/ui/modules/{hash:[0-9a-f]{64}}.js",
            "/healthz"),
        publicPaths);
    assertFalse(publicPaths.contains("/api/v1/status/ready"));
  }
}
