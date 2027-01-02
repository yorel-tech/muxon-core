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

import com.yorel.muxon.plugins.PluginManifest;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A plugin as administrators see it. */
public record PluginView(
    UUID id,
    String name,
    String version,
    String displayName,
    String source,
    String status,
    String lastError,
    String whenUnavailable,
    String grpcAddress,
    Instant createdAt,
    Instant updatedAt,
    Instant certificateEndsAt,
    HealthCheck lastHealthCheck,
    List<Capability> capabilities,
    List<Permission> permissions,
    List<Route> routes,
    List<Module> modules) {

  /**
   * @param type as in the manifest
   * @param supported false when this edition does not have it
   * @param kinds the kinds of request, for {@code request-check}
   */
  public record Capability(
      String type,
      String name,
      boolean optional,
      boolean accepted,
      boolean supported,
      List<String> kinds) {}

  public record Permission(String action, String scope, String description, Set<String> roles) {}

  public record Route(String method, String path, String scope, String permission) {}

  public record Module(
      String id,
      String displayName,
      String place,
      String group,
      List<String> requiredPermissions,
      List<String> targetKinds) {}

  public record HealthCheck(Instant checkedAt, boolean healthy, String error, Integer latencyMs) {}

  /** What a plugin needs to prove who it is. Shown once. */
  public record Certificate(String certificate, String privateKey, String caCertificate) {}

  static String scope(boolean tenantScope) {
    return tenantScope ? "TENANT" : "SYSTEM";
  }

  static List<Permission> permissions(PluginManifest manifest) {
    return manifest.permissions().stream()
        .map(p -> new Permission(p.action(), scope(p.tenantScope()), p.description(), p.roles()))
        .toList();
  }

  static List<Route> routes(PluginManifest manifest) {
    return manifest.routes().stream()
        .map(r -> new Route(r.method(), r.path(), scope(r.tenantScope()), r.permission()))
        .toList();
  }

  static List<Module> modules(PluginManifest manifest) {
    return manifest.modules().stream()
        .map(
            m ->
                new Module(
                    m.id(),
                    m.displayName(),
                    m.place(),
                    m.group(),
                    m.requiredPermissions(),
                    m.targetKinds()))
        .toList();
  }
}
