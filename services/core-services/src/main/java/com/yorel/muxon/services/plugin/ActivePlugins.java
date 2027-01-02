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

import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.PermissionDefinition;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.DeclaredPermission;
import com.yorel.muxon.plugins.PluginManifest.InvalidManifestException;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * The plugins that work now, in memory, and their permissions in the {@link PermissionRegistry}.
 * Every copy of Muxon loads them when it starts and whenever a plugin changes.
 */
@Component
public class ActivePlugins {

  /** The key of a change that makes old certificates invalid. */
  static final String CERTIFICATES = "certificates";

  static final String STATE = "state";

  private static final Logger log = LoggerFactory.getLogger(ActivePlugins.class);
  private static final String SOURCE = "plugin:";
  private static final String DISABLED = " (disabled)";

  private record Row(
      UUID id,
      String name,
      String status,
      PluginManifest manifest,
      Set<String> accepted,
      boolean refuse,
      long certificatesFrom) {
    boolean active() {
      return !"DISABLED".equals(status);
    }
  }

  private final JdbcTemplate db;
  private final TransactionTemplate ownTransaction;
  private final ObjectMapper json;
  private final PermissionRegistry permissions;
  private final PluginConnections connections;
  private final CacheChanges cacheChanges;

  private volatile Map<String, ActivePlugin> byName = Map.of();

  public ActivePlugins(
      JdbcTemplate db,
      PlatformTransactionManager transactions,
      ObjectMapper json,
      PermissionRegistry permissions,
      PluginConnections connections,
      CacheChanges cacheChanges) {
    this.db = db;
    this.json = json;
    this.permissions = permissions;
    this.connections = connections;
    this.cacheChanges = cacheChanges;
    ownTransaction = new TransactionTemplate(transactions);
    // A change is heard when its transaction has just ended, but is still bound to the thread.
    ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    ownTransaction.setReadOnly(true);
  }

  @PostConstruct
  void start() {
    cacheChanges.onChange(CacheChanges.PLUGINS, this::changed);
    reload();
  }

  private void changed(String key) {
    try {
      reload();
    } catch (RuntimeException e) {
      // Without the database no request works. This runs again when it is back.
      log.warn("Plugins could not be loaded again: {}", e.getMessage());
    }
    // Without a key, messages may have been lost.
    if (key == null || key.equals(CERTIFICATES)) {
      connections.reconnect();
    }
  }

  /** Reads what is committed. */
  public synchronized void reload() {
    List<Row> rows = ownTransaction.execute(status -> read());
    Map<String, ActivePlugin> active = new LinkedHashMap<>();
    for (Row row : rows) {
      if (row.active()) {
        active.put(
            row.name(),
            new ActivePlugin(
                row.id(),
                row.manifest(),
                "DEGRADED".equals(row.status()),
                row.accepted(),
                row.refuse(),
                row.certificatesFrom()));
      }
    }
    registerPermissions(rows, active);
    byName = Map.copyOf(active);
  }

  private List<Row> read() {
    List<Row> rows = new ArrayList<>();
    db.query(
        "SELECT p.id, p.name, p.status, p.manifest, p.when_unavailable,"
            + " COALESCE(c.valid_from_ms, 0) AS valid_from_ms,"
            + " ARRAY(SELECT DISTINCT replace(lower(a.capability_type::text), '_', '-')"
            + "   FROM plugin_capabilities a WHERE a.plugin_id = p.id AND a.accepted) AS accepted"
            + " FROM plugins p LEFT JOIN plugin_certificates c ON c.plugin_name = p.name"
            + " WHERE p.source = 'EXTERNAL' AND p.status IN ('ACTIVE', 'DEGRADED', 'DISABLED')"
            + " ORDER BY p.updated_at DESC, p.id",
        result -> {
          String name = result.getString("name");
          try {
            rows.add(
                new Row(
                    result.getObject("id", UUID.class),
                    name,
                    result.getString("status"),
                    manifest(result.getString("manifest")),
                    Set.of((String[]) result.getArray("accepted").getArray()),
                    "REFUSE".equals(result.getString("when_unavailable")),
                    result.getLong("valid_from_ms")));
          } catch (InvalidManifestException e) {
            // From before manifests were checked as strictly as now.
            log.warn("The plugin {} is ignored. {}", name, e.getMessage());
          }
        });
    return rows;
  }

  private PluginManifest manifest(String text) {
    return PluginManifest.parse(
        text == null ? null : json.readValue(text, new TypeReference<Map<String, Object>>() {}));
  }

  /**
   * The permissions of plugins that are disabled stay known, so that roles keep them. They have a
   * source of their own, because another version of the same plugin can be active.
   */
  private void registerPermissions(List<Row> rows, Map<String, ActivePlugin> active) {
    Map<String, Map<String, DeclaredPermission>> wanted = new LinkedHashMap<>();
    for (Row row : rows) {
      String source = SOURCE + row.name();
      Map<String, DeclaredPermission> disabled =
          wanted.computeIfAbsent(source + DISABLED, key -> new LinkedHashMap<>());
      Map<String, DeclaredPermission> working =
          wanted.computeIfAbsent(source, key -> new LinkedHashMap<>());
      row.manifest()
          .permissions()
          .forEach(p -> (row.active() ? working : disabled).putIfAbsent(p.action(), p));
    }
    active
        .keySet()
        .forEach(
            name ->
                wanted
                    .get(SOURCE + name + DISABLED)
                    .keySet()
                    .removeAll(wanted.get(SOURCE + name).keySet()));
    permissions.sources().stream()
        .filter(source -> source.startsWith(SOURCE))
        .forEach(source -> wanted.putIfAbsent(source, Map.of()));
    wanted.forEach(
        (source, declared) -> {
          try {
            permissions.replace(
                source,
                declared.values().stream().map(ActivePlugins::definition).toList(),
                declared.values().stream()
                    .collect(
                        Collectors.toMap(DeclaredPermission::action, DeclaredPermission::roles)),
                !source.endsWith(DISABLED));
          } catch (IllegalStateException e) {
            // A new version of Muxon brought an action that the plugin had before.
            log.error("Permissions of {} do not count. {}", source, e.getMessage());
          }
        });
  }

  private static PermissionDefinition definition(DeclaredPermission p) {
    return new PermissionDefinition(
        p.action(),
        p.description(),
        p.tenantScope() ? Permission.Scope.TENANT : Permission.Scope.SYSTEM);
  }

  /** Who else than this plugin has an action already, for each of its actions that is taken. */
  Map<String, Set<String>> takenActions(PluginManifest manifest) {
    String own = SOURCE + manifest.name();
    return manifest.permissions().stream()
        .map(DeclaredPermission::action)
        .collect(
            Collectors.toMap(
                Function.identity(),
                action ->
                    permissions.sourcesOf(action).stream()
                        .filter(s -> !s.equals(own) && !s.equals(own + DISABLED))
                        .collect(Collectors.toSet())))
        .entrySet()
        .stream()
        .filter(e -> !e.getValue().isEmpty())
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /** Whether an action is the one of this plugin, which is or was active. */
  boolean belongsTo(String action, String plugin) {
    return permissions.sourcesOf(action).stream()
        .anyMatch(s -> s.equals(SOURCE + plugin) || s.equals(SOURCE + plugin + DISABLED));
  }

  public Optional<ActivePlugin> find(String name) {
    return Optional.ofNullable(byName.get(name));
  }

  public Collection<ActivePlugin> all() {
    return byName.values();
  }
}
