/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.DeclaredPermission;
import com.yorel.muxon.plugins.PluginManifest.Route;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Active plugins for unit tests. */
public final class TestPlugins {

  private TestPlugins() {}

  /** A plugin with routes in both scopes that checks VM_CREATE. */
  public static ActivePlugin plugin(String name, boolean degraded, String... accepted) {
    return new ActivePlugin(
        UUID.randomUUID(),
        new PluginManifest(
            name,
            "1",
            name,
            1,
            name + ":9100",
            null,
            List.of(),
            List.of(
                new DeclaredPermission(name + ":read", "", true, Set.of()),
                new DeclaredPermission(name + ":write", "", true, Set.of()),
                new DeclaredPermission(name + ":admin", "", false, Set.of())),
            List.of(
                new Route("GET", "/items/{id}", true, name + ":read"),
                new Route("POST", "/items", true, name + ":write"),
                new Route("GET", "/items/{id}", false, name + ":admin")),
            List.of(),
            Set.of("VM_CREATE")),
        degraded,
        Set.of(accepted),
        false,
        1000);
  }

  public static ActivePlugins active(ActivePlugin... plugins) {
    ActivePlugins active = mock(ActivePlugins.class);
    when(active.all()).thenReturn(List.of(plugins));
    when(active.find(anyString()))
        .thenAnswer(
            call ->
                List.of(plugins).stream()
                    .filter(p -> p.name().equals(call.getArgument(0)))
                    .findFirst());
    return active;
  }
}
