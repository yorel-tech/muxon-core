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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

class PermissionValidationListenerTest {

  @Test
  void reportsUnmarkedDoubleMarkedAndUnknownActions() {
    List<String> violations =
        PermissionValidationListener.validate(
            HandlerMappingScanner.scan("authztest.fixtures"), PermissionRegistry.coreOnly());

    assertEquals(6, violations.size(), String.join("\n", violations));
    assertTrue(violations.stream().anyMatch(v -> v.startsWith("BareController#bare ")));
    assertTrue(
        violations.stream()
            .anyMatch(
                v ->
                    v.startsWith("FixtureController#unmarkedHandler ")
                        && v.endsWith("no authorization marker")));
    assertTrue(
        violations.stream()
            .anyMatch(
                v ->
                    v.startsWith("FixtureController#twiceMarkedHandler ")
                        && v.contains("more than one")));
    assertTrue(
        violations.stream()
            .anyMatch(
                v ->
                    v.startsWith("UnmarkedFixtureController#unknownAction ")
                        && v.contains("unknown permission action 'vm:teleport'")));
    // Annotations may only reference actions known at startup (core and enterprise).
    assertTrue(
        violations.stream()
            .anyMatch(
                v ->
                    v.startsWith("FixtureController#pluginHandler ")
                        && v.contains("unknown permission action 'pod:read'")));
    assertTrue(
        violations.stream()
            .anyMatch(
                v ->
                    v.startsWith("FixtureController#pluginRouteHandler ")
                        && v.contains("only the routes of plugins")));
  }

  @Test
  void unmarkedControllerFailsContextStartupNamingTheHandler() {
    GenericApplicationContext context = HandlerMappingScanner.context("authztest.fixtures.invalid");
    context.registerBean(PermissionRegistry.class, PermissionRegistry::coreOnly);
    context.registerBean(
        PermissionValidationListener.class,
        () -> new PermissionValidationListener(context.getBean(PermissionRegistry.class), true));

    IllegalStateException e = assertThrows(IllegalStateException.class, context::refresh);

    assertTrue(e.getMessage().contains("BareController#bare"), e.getMessage());
    assertTrue(e.getMessage().contains("vm:teleport"), e.getMessage());
    assertTrue(!e.getMessage().contains("outsideApi"), e.getMessage());
    assertTrue(!e.getMessage().contains("inherits"), e.getMessage());
  }

  @Test
  void escapeHatchLogsInsteadOfFailing() {
    GenericApplicationContext context = HandlerMappingScanner.context("authztest.fixtures.invalid");
    context.registerBean(PermissionRegistry.class, PermissionRegistry::coreOnly);
    context.registerBean(
        PermissionValidationListener.class,
        () -> new PermissionValidationListener(context.getBean(PermissionRegistry.class), false));

    context.refresh();
    context.close();
  }
}
