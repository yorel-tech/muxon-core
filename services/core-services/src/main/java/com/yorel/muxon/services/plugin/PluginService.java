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

import com.yorel.muxon.api.enums.CatalogContributionStatus;
import com.yorel.muxon.api.enums.PluginCapabilityType;
import com.yorel.muxon.api.enums.PluginSource;
import com.yorel.muxon.api.enums.PluginStatus;
import com.yorel.muxon.api.enums.ResourceTypeStatus;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.PluginCapabilityEntity;
import com.yorel.muxon.db.model.PluginEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.PluginCapabilityRepository;
import com.yorel.muxon.db.repository.PluginCatalogContributionRepository;
import com.yorel.muxon.db.repository.PluginRepository;
import com.yorel.muxon.db.repository.ResourceTypeDefinitionRepository;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugin.sdk.PluginIdentity;
import com.yorel.muxon.plugins.PluginAuthority;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.InvalidManifestException;
import com.yorel.muxon.plugins.PluginUnavailableException;
import com.yorel.muxon.services.AuditService;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Registers, activates, changes, disables and removes plugins. */
@Service
public class PluginService {

  private static final Logger log = LoggerFactory.getLogger(PluginService.class);

  /** One activation at a time in all copies, so that two plugins cannot take the same action. */
  private static final long ACTIVATION_LOCK = 7_305_816_402L;

  private static final Set<PluginStatus> WORKING =
      Set.of(PluginStatus.ACTIVE, PluginStatus.DEGRADED);

  private final PluginRepository plugins;
  private final PluginCapabilityRepository capabilities;
  private final ResourceTypeDefinitionRepository resourceTypes;
  private final PluginCatalogContributionRepository catalogItems;
  private final IdpUserRepository users;
  private final PluginContributions contributions;
  private final PluginInspector inspector;
  private final PluginSupport support;
  private final ActivePlugins active;
  private final PluginAuthority authority;
  private final CacheChanges cacheChanges;
  private final AuditService audit;
  private final JdbcTemplate db;
  private final TransactionTemplate transaction;

  public PluginService(
      PluginRepository plugins,
      PluginCapabilityRepository capabilities,
      ResourceTypeDefinitionRepository resourceTypes,
      PluginCatalogContributionRepository catalogItems,
      IdpUserRepository users,
      PluginContributions contributions,
      PluginInspector inspector,
      PluginSupport support,
      ActivePlugins active,
      PluginAuthority authority,
      CacheChanges cacheChanges,
      AuditService audit,
      JdbcTemplate db,
      PlatformTransactionManager transactions) {
    this.plugins = plugins;
    this.capabilities = capabilities;
    this.resourceTypes = resourceTypes;
    this.catalogItems = catalogItems;
    this.users = users;
    this.contributions = contributions;
    this.inspector = inspector;
    this.support = support;
    this.active = active;
    this.authority = authority;
    this.cacheChanges = cacheChanges;
    this.audit = audit;
    this.db = db;
    this.transaction = new TransactionTemplate(transactions);
  }

  /**
   * @param certificate null when the plugin has one from an earlier version
   */
  public record Registered(PluginView plugin, PluginView.Certificate certificate) {}

  /**
   * @throws InvalidManifestException when the manifest is not valid
   * @throws PluginDuplicateException when this version is registered already
   */
  public Registered register(Map<String, Object> source) {
    return register(source, true);
  }

  Registered register(Map<String, Object> source, boolean issueCertificate) {
    PluginManifest manifest = PluginManifest.parse(source);
    return transaction.execute(
        status -> {
          lock();
          if (plugins.existsByNameAndVersion(manifest.name(), manifest.version())) {
            throw new PluginDuplicateException(
                "The plugin %s %s is registered already"
                    .formatted(manifest.name(), manifest.version()));
          }
          PluginEntity plugin = new PluginEntity();
          plugin.setName(manifest.name());
          plugin.setVersion(manifest.version());
          plugin.setSource(PluginSource.EXTERNAL);
          plugin.setStatus(PluginStatus.REGISTERED);
          plugin.setManifest(source);
          plugin.setGrpcAddress(manifest.address());
          PluginEntity saved = plugins.saveAndFlush(plugin);
          declare(saved, manifest);
          PluginView.Certificate certificate =
              issueCertificate && certificateEnd(manifest.name()) == null
                  ? bundle(authority.issue(manifest.name()))
                  : null;
          audit("plugin:register", saved, Map.of());
          return new Registered(view(saved), certificate);
        });
  }

  private void declare(PluginEntity plugin, PluginManifest manifest) {
    for (PluginManifest.Capability declared : manifest.capabilities()) {
      PluginCapabilityEntity capability = new PluginCapabilityEntity();
      capability.setPlugin(plugin);
      capability.setCapabilityType(PluginCapabilityType.ofType(declared.type()));
      capability.setCapabilityName(declared.name());
      capability.setConfig(declared.config());
      capability.setOptional(declared.optional());
      capabilities.save(capability);
    }
    capabilities.flush();
  }

  private static PluginView.Certificate bundle(PluginIdentity identity) {
    return new PluginView.Certificate(
        PluginCertificates.pem(identity.certificate()),
        PluginCertificates.pem(identity.privateKey()),
        PluginCertificates.pem(identity.authority()));
  }

  /**
   * Checks the running plugin first. Another version that is active stays so when this fails.
   *
   * @param accepted the capability types that the administrator accepts
   * @param whenUnavailable ALLOW or REFUSE, or null to keep what the version before had
   * @throws PluginRegistrationException when it cannot be activated. The plugin keeps the reason.
   */
  public PluginView activate(UUID id, Set<String> accepted, String whenUnavailable) {
    PluginEntity plugin = require(id);
    if (plugin.getSource() == PluginSource.BUILTIN) {
      throw new PluginRegistrationException("A built-in provider is always active");
    }
    try {
      PluginManifest manifest = manifest(plugin);
      requireAcceptable(manifest, accepted, whenUnavailable);
      Map<String, byte[]> code = inspector.inspect(target(plugin), manifest, accepted);
      return inLockedTransaction(
          () -> apply(require(id), manifest, accepted, whenUnavailable, code));
    } catch (PluginRegistrationException
        | InvalidManifestException
        | PluginUnavailableException e) {
      // The kit tries again and again.
      if (!e.getMessage().equals(plugin.getLastError())) {
        log.warn(
            "Plugin {} {} was not activated: {}",
            plugin.getName(),
            plugin.getVersion(),
            e.getMessage());
      }
      db.update("UPDATE plugins SET last_error = ? WHERE id = ?", e.getMessage(), id);
      throw new PluginRegistrationException(e.getMessage());
    }
  }

  private PluginView apply(
      PluginEntity plugin,
      PluginManifest manifest,
      Set<String> accepted,
      String whenUnavailable,
      Map<String, byte[]> code) {
    requireFreeActions(manifest);
    String setting = whenUnavailable;
    for (PluginEntity other : plugins.findByName(manifest.name())) {
      if (!other.getId().equals(plugin.getId()) && WORKING.contains(other.getStatus())) {
        setting = setting != null ? setting : other.getWhenUnavailable();
        rest(other);
      }
    }
    // The index allows one active version, so the old one has to be out first.
    plugins.flush();
    plugin.setStatus(PluginStatus.ACTIVE);
    plugin.setLastError(null);
    if (setting != null) {
      plugin.setWhenUnavailable(setting);
    }
    plugins.saveAndFlush(plugin);
    accept(plugin, accepted);
    contributions.activate(plugin, manifest, accepted, code);
    audit(
        "plugin:activate",
        plugin,
        Map.of(
            "accepted", new TreeSet<>(accepted), "whenUnavailable", plugin.getWhenUnavailable()));
    cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.STATE);
    log.info("Plugin {} {} is active with {}", plugin.getName(), plugin.getVersion(), accepted);
    return view(plugin);
  }

  /**
   * Registers this version if it is new, and activates it.
   *
   * @param accepted what the operator accepted, or null for an upgrade. The plugin then keeps what
   *     it had, and stays off when an administrator disabled it.
   */
  void activateFromKit(Map<String, Object> source, Set<String> accepted) {
    PluginManifest manifest = PluginManifest.parse(source);
    List<PluginEntity> versions = plugins.findByName(manifest.name());
    PluginEntity working =
        versions.stream().filter(p -> WORKING.contains(p.getStatus())).findFirst().orElse(null);
    PluginEntity same =
        versions.stream()
            .filter(p -> p.getVersion().equals(manifest.version()))
            .findFirst()
            .orElse(null);
    Set<String> next = accepted;
    if (next == null) {
      if (working == null) {
        return;
      }
      next = new HashSet<>(acceptedBy(working.getId()));
      next.removeIf(type -> !manifest.declares(type));
    }
    UUID id;
    if (same == null) {
      id = register(source, false).plugin().id();
    } else {
      id = same.getId();
      if (!source.equals(same.getManifest())) {
        // A build from a branch keeps its version.
        replaceManifest(id, source, manifest);
      } else if (same == working && next.equals(acceptedBy(id))) {
        return;
      }
    }
    activate(id, next, null);
  }

  private void replaceManifest(UUID id, Map<String, Object> source, PluginManifest manifest) {
    inLockedTransaction(
        () -> {
          PluginEntity plugin = require(id);
          Set<String> accepted = acceptedBy(id);
          plugin.setManifest(source);
          plugin.setGrpcAddress(manifest.address());
          plugins.saveAndFlush(plugin);
          capabilities.deleteAll(capabilities.findByPluginId(id));
          capabilities.flush();
          declare(plugin, manifest);
          accept(plugin, accepted);
          // The address may be another one.
          cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.CERTIFICATES);
          return null;
        });
  }

  void disableAll(String name) {
    plugins.findByName(name).stream()
        .filter(p -> WORKING.contains(p.getStatus()))
        .forEach(p -> disable(p.getId()));
  }

  /**
   * Changes an active plugin.
   *
   * @param accepted all capability types that it has from now on, or null for no change
   * @param whenUnavailable ALLOW or REFUSE, or null for no change
   */
  public PluginView change(UUID id, Set<String> accepted, String whenUnavailable) {
    PluginEntity plugin = require(id);
    PluginManifest manifest = manifest(plugin);
    requireWorking(plugin);
    Set<String> before = acceptedBy(id);
    Set<String> after = accepted == null ? before : accepted;
    requireAcceptable(manifest, after, whenUnavailable);
    Set<String> added = new HashSet<>(after);
    added.removeAll(before);
    // Nothing is asked when it only loses a capability, because that must work while it is down.
    Map<String, byte[]> code;
    try {
      code = added.isEmpty() ? Map.of() : inspector.inspect(target(plugin), manifest, added);
    } catch (PluginUnavailableException e) {
      throw new PluginRegistrationException(e.getMessage());
    }
    return inLockedTransaction(
        () -> {
          PluginEntity current = require(id);
          requireWorking(current);
          if (whenUnavailable != null) {
            current.setWhenUnavailable(whenUnavailable);
            plugins.saveAndFlush(current);
          }
          if (!after.equals(before)) {
            accept(current, after);
            contributions.change(current, manifest, after, added, code);
          }
          audit(
              "plugin:update",
              current,
              Map.of(
                  "accepted",
                  new TreeSet<>(after),
                  "whenUnavailable",
                  current.getWhenUnavailable()));
          cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.STATE);
          return view(current);
        });
  }

  private static void requireWorking(PluginEntity plugin) {
    if (plugin.getSource() == PluginSource.BUILTIN || !WORKING.contains(plugin.getStatus())) {
      throw new PluginRegistrationException("Only an active plugin can be changed");
    }
  }

  private void requireAcceptable(
      PluginManifest manifest, Set<String> accepted, String whenUnavailable) {
    if (whenUnavailable != null && !Set.of("ALLOW", "REFUSE").contains(whenUnavailable)) {
      throw new PluginRegistrationException("whenUnavailable must be ALLOW or REFUSE");
    }
    if (!PluginManifest.SUPPORTED_CONTRACTS.contains(manifest.contract())) {
      throw new PluginRegistrationException(
          "The plugin needs version %d of the plugin interface. Muxon supports %s."
              .formatted(manifest.contract(), PluginManifest.SUPPORTED_CONTRACTS));
    }
    if (manifest.address() == null) {
      throw new PluginRegistrationException(
          "Muxon cannot start the image of a plugin yet. Run it yourself, and give its address.");
    }
    Set<String> unknown = new TreeSet<>(accepted);
    manifest.capabilities().forEach(c -> unknown.remove(c.type()));
    if (!unknown.isEmpty()) {
      throw new PluginRegistrationException(
          "The plugin does not declare " + String.join(", ", unknown));
    }
    List<String> missing = support.missing(manifest, accepted);
    String notAccepted =
        manifest.capabilities().stream()
            .filter(c -> !c.optional() && !accepted.contains(c.type()))
            .map(PluginManifest.Capability::type)
            .distinct()
            .collect(Collectors.joining(", "));
    if (!notAccepted.isEmpty()) {
      throw new PluginRegistrationException(
          "The plugin needs these capabilities, which were not accepted: " + notAccepted);
    }
    if (!missing.isEmpty()) {
      throw new PluginRegistrationException(
          "This Muxon does not have what the plugin needs: " + String.join(", ", missing));
    }
  }

  private void requireFreeActions(PluginManifest manifest) {
    active.reload();
    Map<String, Set<String>> taken = active.takenActions(manifest);
    if (!taken.isEmpty()) {
      throw new PluginRegistrationException(
          "These permissions exist already: "
              + taken.keySet().stream().sorted().collect(Collectors.joining(", ")));
    }
  }

  private void accept(PluginEntity plugin, Set<String> accepted) {
    for (PluginCapabilityEntity capability : capabilities.findByPluginId(plugin.getId())) {
      capability.setAccepted(accepted.contains(capability.getCapabilityType().type()));
      capabilities.save(capability);
    }
    capabilities.flush();
  }

  Set<String> acceptedBy(UUID id) {
    return capabilities.findByPluginId(id).stream()
        .filter(PluginCapabilityEntity::isAccepted)
        .map(c -> c.getCapabilityType().type())
        .collect(Collectors.toUnmodifiableSet());
  }

  public PluginView disable(UUID id) {
    return inLockedTransaction(
        () -> {
          PluginEntity plugin = require(id);
          if (plugin.getSource() == PluginSource.BUILTIN) {
            throw new PluginRegistrationException("A built-in provider cannot be disabled");
          }
          rest(plugin);
          audit("plugin:disable", plugin, Map.of());
          cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.STATE);
          log.info("Plugin {} {} is disabled", plugin.getName(), plugin.getVersion());
          return view(plugin);
        });
  }

  private void rest(PluginEntity plugin) {
    plugin.setStatus(PluginStatus.DISABLED);
    plugins.save(plugin);
    resourceTypes
        .findByPluginId(plugin.getId())
        .forEach(
            kind -> {
              kind.setStatus(ResourceTypeStatus.UNAVAILABLE);
              resourceTypes.save(kind);
            });
    catalogItems
        .findByPluginId(plugin.getId())
        .forEach(
            item -> {
              item.setStatus(CatalogContributionStatus.HIDDEN);
              catalogItems.save(item);
            });
  }

  /** Removes a plugin that is not active, and with its last version everything that it had. */
  public void delete(UUID id) {
    inLockedTransaction(
        () -> {
          PluginEntity plugin = require(id);
          if (plugin.getSource() == PluginSource.BUILTIN) {
            throw new PluginRegistrationException("Built-in plugins cannot be deleted");
          }
          if (WORKING.contains(plugin.getStatus())) {
            throw new PluginRegistrationException("Disable the plugin before you remove it");
          }
          resourceTypes.deleteAll(resourceTypes.findByPluginId(id));
          resourceTypes.flush();
          plugins.delete(plugin);
          plugins.flush();
          if (plugins.findByName(plugin.getName()).isEmpty()) {
            forget(plugin);
          }
          audit("plugin:delete", plugin, Map.of());
          cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.CERTIFICATES);
          log.info("Plugin {} {} is removed", plugin.getName(), plugin.getVersion());
          return null;
        });
  }

  private void forget(PluginEntity plugin) {
    // A later plugin with this name must not be reachable with the certificates of this one.
    authority.reset(plugin.getName());
    db.update(
        "UPDATE plugin_certificates SET newest_ends_at = NULL WHERE plugin_name = ?",
        plugin.getName());
    try {
      // Only what was ever active is in roles. A version that never was can name any action.
      Object[] own =
          PluginManifest.parse(plugin.getManifest()).permissions().stream()
              .map(PluginManifest.DeclaredPermission::action)
              .filter(action -> active.belongsTo(action, plugin.getName()))
              .toArray();
      if (own.length > 0) {
        db.update(
            "DELETE FROM custom_role_permissions WHERE action IN (%s)"
                .formatted(String.join(", ", java.util.Collections.nCopies(own.length, "?"))),
            own);
        cacheChanges.changedAll(CacheChanges.CUSTOM_ROLES);
      }
    } catch (InvalidManifestException e) {
      log.debug("The removed plugin had no valid manifest", e);
    }
  }

  /** Makes all certificates of a plugin invalid, and returns a new one. */
  public PluginView.Certificate resetCertificates(UUID id) {
    return inLockedTransaction(
        () -> {
          PluginEntity plugin = require(id);
          if (plugin.getSource() == PluginSource.BUILTIN) {
            throw new PluginRegistrationException("A built-in provider has no certificate");
          }
          authority.reset(plugin.getName());
          PluginView.Certificate next = bundle(authority.issue(plugin.getName()));
          audit("plugin:reset_certificates", plugin, Map.of());
          cacheChanges.changed(CacheChanges.PLUGINS, ActivePlugins.CERTIFICATES);
          return next;
        });
  }

  public List<PluginView> list() {
    return plugins.findAll().stream()
        .sorted(
            java.util.Comparator.comparing(PluginEntity::getName)
                .thenComparing(PluginEntity::getCreatedAt))
        .map(this::view)
        .toList();
  }

  public PluginView get(UUID id) {
    return view(require(id));
  }

  PluginEntity require(UUID id) {
    return plugins
        .findById(id)
        .orElseThrow(() -> new PluginNotFoundException("Plugin not found: " + id));
  }

  private static PluginManifest manifest(PluginEntity plugin) {
    return PluginManifest.parse(plugin.getManifest());
  }

  static PluginConnections.Target target(PluginEntity plugin) {
    return new PluginConnections.Target(plugin.getId(), plugin.getName(), plugin.getGrpcAddress());
  }

  private <T> T inLockedTransaction(java.util.function.Supplier<T> work) {
    return transaction.execute(
        status -> {
          lock();
          return work.get();
        });
  }

  private void lock() {
    db.query("SELECT pg_advisory_xact_lock(?)", row -> {}, ACTIVATION_LOCK);
  }

  private Timestamp certificateEnd(String name) {
    List<Timestamp> rows =
        db.queryForList(
            "SELECT newest_ends_at FROM plugin_certificates"
                + " WHERE plugin_name = ? AND newest_ends_at IS NOT NULL",
            Timestamp.class,
            name);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private void audit(String action, PluginEntity plugin, Map<String, Object> details) {
    Map<String, Object> data = new HashMap<>(details);
    data.put("name", plugin.getName());
    data.put("version", plugin.getVersion());
    audit.logAction(action, currentUser().orElse(null), null, plugin.getId(), data);
  }

  Optional<IdpUserEntity> currentUser() {
    Authentication caller = SecurityContextHolder.getContext().getAuthentication();
    return caller != null && caller.getPrincipal() instanceof UserPrincipal user
        ? users.findByExternalId(user.id()).stream().findFirst()
        : Optional.empty();
  }

  private PluginView view(PluginEntity plugin) {
    PluginManifest manifest = null;
    String error = plugin.getLastError();
    try {
      manifest = plugin.getSource() == PluginSource.BUILTIN ? null : manifest(plugin);
    } catch (InvalidManifestException e) {
      error = error != null ? error : e.getMessage();
    }
    Timestamp ends = certificateEnd(plugin.getName());
    return new PluginView(
        plugin.getId(),
        plugin.getName(),
        plugin.getVersion(),
        manifest == null ? plugin.getName() : manifest.displayName(),
        plugin.getSource().name(),
        plugin.getStatus().name(),
        error,
        plugin.getWhenUnavailable(),
        plugin.getGrpcAddress(),
        plugin.getCreatedAt(),
        plugin.getUpdatedAt(),
        ends == null ? null : ends.toInstant(),
        lastHealthCheck(plugin.getId()),
        capabilityViews(plugin, manifest),
        manifest == null ? List.of() : PluginView.permissions(manifest),
        manifest == null ? List.of() : PluginView.routes(manifest),
        manifest == null ? List.of() : PluginView.modules(manifest));
  }

  private List<PluginView.Capability> capabilityViews(
      PluginEntity plugin, PluginManifest manifest) {
    List<PluginView.Capability> views = new ArrayList<>();
    for (PluginCapabilityEntity capability : capabilities.findByPluginId(plugin.getId())) {
      String type = capability.getCapabilityType().type();
      boolean checks = PluginManifest.CHECK.equals(type) && manifest != null;
      views.add(
          new PluginView.Capability(
              type,
              capability.getCapabilityName(),
              capability.isOptional(),
              capability.isAccepted(),
              manifest == null
                  ? support.hasType(type)
                  : support.missing(manifest, Set.of(type)).isEmpty(),
              checks ? manifest.checkedKinds().stream().sorted().toList() : List.of()));
    }
    return views;
  }

  private PluginView.HealthCheck lastHealthCheck(UUID id) {
    List<PluginView.HealthCheck> rows =
        db.query(
            "SELECT checked_at, success, error_detail, latency_ms FROM plugin_health_log"
                + " WHERE plugin_id = ? ORDER BY checked_at DESC LIMIT 1",
            (row, i) ->
                new PluginView.HealthCheck(
                    row.getTimestamp("checked_at").toInstant(),
                    row.getBoolean("success"),
                    row.getString("error_detail"),
                    row.getInt("latency_ms")),
            id);
    return rows.isEmpty() ? null : rows.getFirst();
  }
}
