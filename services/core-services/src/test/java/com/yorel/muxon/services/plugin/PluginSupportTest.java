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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.plugins.PluginManifest;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginSupportTest {

  private final PluginManifest manifest = TestPlugins.plugin("limits", false).manifest();

  private static PluginHostModule module(String capability) {
    PluginHostModule module = mock(PluginHostModule.class);
    when(module.capability()).thenReturn(capability);
    return module;
  }

  @Test
  void whatAnEditionContainsIsWhatPluginsCanHave() {
    PluginSupport core =
        new PluginSupport(List.of(module(null), module("email-sender")), List.of());

    assertTrue(core.hasType("email-sender"));
    assertTrue(core.hasType("api"));
    assertFalse(core.hasType("usage-reader"));
    assertEquals(
        List.of("request-check", "usage-reader"),
        core.missing(manifest, Set.of("api", "usage-reader", "request-check")));
  }

  @Test
  void aKindOfRequestThatNobodyAsksAboutIsNamed() {
    PluginSupport other = new PluginSupport(List.of(), List.of(() -> Set.of("VM_RESIZE")));
    assertEquals(
        List.of("request-check of VM_CREATE"), other.missing(manifest, Set.of("request-check")));

    PluginSupport fitting = new PluginSupport(List.of(), List.of(() -> Set.of("VM_CREATE")));
    assertEquals(List.of(), fitting.missing(manifest, Set.of("request-check")));
  }
}
