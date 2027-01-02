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

import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** The pages of plugins in the console, and their code. */
@Service
public class UiExtensionService {

  private static final String ACTIVE =
      " FROM plugin_ui_modules m JOIN plugins p ON p.id = m.plugin_id"
          + " WHERE p.status IN ('ACTIVE', 'DEGRADED') AND m.code_hash IS NOT NULL";

  private final JdbcTemplate db;
  private final AuthorizationService authorization;

  public UiExtensionService(JdbcTemplate db, AuthorizationService authorization) {
    this.db = db;
    this.authorization = authorization;
  }

  /**
   * @param permissions those of the plugin that the user has here, for the page to show or hide
   *     controls
   */
  public record UiModuleEntry(
      String plugin,
      String pluginName,
      String id,
      String displayName,
      String moduleUrl,
      String place,
      String group,
      List<String> targetKinds,
      List<String> permissions) {}

  private record Row(
      String plugin,
      String pluginName,
      String id,
      String displayName,
      String moduleUrl,
      String place,
      String group,
      List<String> targetKinds,
      List<String> required,
      List<String> declared) {}

  /**
   * The modules that the user may see.
   *
   * @param tenantId for the tenant portal, or null for the system portal
   */
  public List<UiModuleEntry> list(UserPrincipal user, UUID tenantId) {
    if (tenantId != null && !authorization.hasAccessToTenant(user.id(), tenantId.toString())) {
      return List.of();
    }
    Set<String> places =
        tenantId == null ? Set.of("system-navigation", "tenant-tab") : Set.of("tenant-navigation");
    return db
        .query(
            "SELECT p.name, COALESCE(p.manifest->'metadata'->>'displayName', p.name) AS shown,"
                + " m.module_id, m.display_name, m.module_url, m.place, m.nav_group,"
                + " m.target_kinds, m.required_permissions,"
                + " ARRAY(SELECT d->>'action' FROM jsonb_array_elements("
                + "   COALESCE(p.manifest->'spec'->'permissions', '[]')) d) AS declared"
                + ACTIVE
                + " ORDER BY p.name, m.display_name",
            (row, i) ->
                new Row(
                    row.getString("name"),
                    row.getString("shown"),
                    row.getString("module_id"),
                    row.getString("display_name"),
                    row.getString("module_url"),
                    row.getString("place"),
                    row.getString("nav_group"),
                    texts(row.getArray("target_kinds")),
                    texts(row.getArray("required_permissions")),
                    texts(row.getArray("declared"))))
        .stream()
        .filter(m -> m.place() == null || places.contains(m.place()))
        .filter(m -> m.required().stream().allMatch(action -> may(user, action, tenantId)))
        .map(
            m ->
                new UiModuleEntry(
                    m.plugin(),
                    m.pluginName(),
                    m.id(),
                    m.displayName(),
                    m.moduleUrl(),
                    m.place(),
                    m.group(),
                    m.targetKinds(),
                    m.declared().stream().filter(a -> may(user, a, tenantId)).toList()))
        .toList();
  }

  private boolean may(UserPrincipal user, String action, UUID tenantId) {
    return tenantId == null
        ? authorization.isAllowed(user, action, Scope.SYSTEM, null)
        : authorization.isAllowedForTenant(user, action, tenantId.toString());
  }

  private static List<String> texts(java.sql.Array array) throws java.sql.SQLException {
    return array == null ? List.of() : Arrays.asList((String[]) array.getArray());
  }

  /** The code of an active plugin with this SHA-256 hash. */
  public Optional<byte[]> code(String hash) {
    return db
        .query(
            "SELECT m.code" + ACTIVE + " AND m.code_hash = ? LIMIT 1",
            (row, i) -> row.getBytes(1),
            hash)
        .stream()
        .findFirst();
  }
}
