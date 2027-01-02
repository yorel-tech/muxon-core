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

import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginManifest;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A plugin that is {@code ACTIVE} or {@code DEGRADED}.
 *
 * @param accepted capability types that the administrator accepted
 * @param refuseWhenUnavailable whether a request is refused when the plugin does not answer about
 *     it
 * @param certificatesFrom certificates from before this time, in milliseconds since 1970, are not
 *     accepted
 */
public record ActivePlugin(
    UUID id,
    PluginManifest manifest,
    boolean degraded,
    Set<String> accepted,
    boolean refuseWhenUnavailable,
    long certificatesFrom) {

  /** Capability types that only Enterprise has. */
  private static final Set<String> ENTERPRISE = Set.of(PluginManifest.USAGE, PluginManifest.CHECK);

  public String name() {
    return manifest.name();
  }

  public boolean has(String capability) {
    return accepted.contains(capability);
  }

  /** Whether the plugin belongs to Enterprise, so that its changes need a license. */
  public boolean needsEnterprise() {
    return accepted.stream().anyMatch(ENTERPRISE::contains);
  }

  public boolean declaresPermission(String action) {
    return manifest.permissions().stream().anyMatch(p -> p.action().equals(action));
  }

  /** Those of the actions that this plugin declared. */
  public Set<String> ownOf(Set<String> actions) {
    return actions.stream()
        .filter(this::declaresPermission)
        .collect(Collectors.toUnmodifiableSet());
  }

  public PluginConnections.Target target() {
    return new PluginConnections.Target(id, name(), manifest.address());
  }
}
