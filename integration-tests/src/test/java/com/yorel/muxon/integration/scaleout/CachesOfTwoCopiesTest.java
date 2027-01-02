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
package com.yorel.muxon.integration.scaleout;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.PermissionRegistry;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.CustomRoleStore;
import com.yorel.muxon.services.UsersService;
import com.yorel.muxon.services.plugin.ActivePlugins;
import com.yorel.muxon.services.plugin.PluginService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** What one copy of Core changes has to reach what another one has cached. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class CachesOfTwoCopiesTest extends StorageIntegrationTestBase {

  private static final Duration PROMISED = Duration.ofSeconds(5);

  @Autowired private Environment environment;
  @Autowired private JdbcTemplate db;
  @Autowired private TransactionTemplate transaction;
  @Autowired private UsersService users;
  @Autowired private CustomRoleStore customRoles;
  @Autowired private PluginService plugins;
  @Autowired private CacheChanges cacheChanges;

  private final UUID tenant = UUID.randomUUID();
  private SecondCore second;

  @BeforeEach
  void startSecondCopy() {
    second = new SecondCore(environment);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "t-" + tenant);
  }

  @AfterEach
  void stopSecondCopy() {
    second.close();
  }

  private UUID userWithRole(String role) {
    db.update(
        "INSERT INTO identity_providers (id, name, protocol, metadata)"
            + " VALUES (?, 'test', 'OIDC', '{}') ON CONFLICT DO NOTHING",
        UUID.randomUUID());
    UUID provider =
        db.queryForObject("SELECT id FROM identity_providers WHERE protocol = 'OIDC'", UUID.class);
    UUID user = UUID.randomUUID();
    db.update(
        "INSERT INTO idp_users (id, identity_provider_id, external_id, username, email)"
            + " VALUES (?, ?, ?, ?, ?)",
        user,
        provider,
        "sub-" + user,
        "user-" + user,
        user + "@example.com");
    db.update(
        "INSERT INTO role_bindings (role_name, subject_id, scope_type, scope_id)"
            + " VALUES (?, ?, 'TENANT', ?)",
        role,
        user.toString(),
        tenant);
    return user;
  }

  private boolean secondCopyAllows(UUID user) {
    return second
        .bean(AuthorizationService.class)
        .isAllowedForTenant(
            new UserPrincipal("sub-" + user, "user", List.of()), "vm:manage", tenant.toString());
  }

  private void within5Seconds(String what, BooleanSupplier condition) {
    Waiting.until(what, PROMISED, condition, () -> "");
  }

  @Test
  void aRemovedRoleIsRefusedOnTheOtherCopy() {
    UUID user = userWithRole("tenant:admin");
    assertTrue(secondCopyAllows(user));

    users.deleteTenantUser(tenant, user);

    within5Seconds("the other copy to refuse the user", () -> !secondCopyAllows(user));
  }

  @Test
  void aRemovedRoleIsRefusedAlsoWhenTheMessageWasLost() {
    UUID user = userWithRole("tenant:admin");
    assertTrue(secondCopyAllows(user));

    // Without a message, as when the connection is cut at the same moment.
    db.update("DELETE FROM role_bindings WHERE subject_id = ?", user.toString());
    assertTrue(secondCopyAllows(user), "the role is cached");
    assertTrue(cutListeningConnections() >= 2);

    within5Seconds("the other copy to refuse the user", () -> !secondCopyAllows(user));

    UUID next = userWithRole("tenant:admin");
    assertTrue(secondCopyAllows(next));
    within5Seconds("both copies to listen again", () -> listeningConnections() >= 2);
    users.deleteTenantUser(tenant, next);
    within5Seconds("the other copy to refuse the next user", () -> !secondCopyAllows(next));
  }

  private int cutListeningConnections() {
    return db.queryForList(
            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                + " WHERE application_name = 'muxon-cache-changes'")
        .size();
  }

  private int listeningConnections() {
    return db.queryForObject(
        "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'muxon-cache-changes'",
        Integer.class);
  }

  @Test
  void aChangedCustomRoleCountsOnTheOtherCopy() {
    String role = "operator-" + tenant;
    UUID id = UUID.randomUUID();
    db.update("INSERT INTO custom_roles (id, name, scope_type) VALUES (?, ?, 'TENANT')", id, role);
    db.update("INSERT INTO custom_role_permissions (role_id, action) VALUES (?, 'vm:manage')", id);
    UUID user = userWithRole(role);
    assertTrue(secondCopyAllows(user));

    transaction.executeWithoutResult(
        status -> {
          db.update("DELETE FROM custom_role_permissions WHERE role_id = ?", id);
          customRoles.forget();
        });

    within5Seconds("the other copy to refuse the user", () -> !secondCopyAllows(user));
  }

  @Test
  void aDisabledPluginDisappearsOnTheOtherCopy() {
    UUID plugin = UUID.randomUUID();
    String name = "p" + plugin.toString().substring(0, 8);
    String action = name + ":read";
    db.update(
        "INSERT INTO plugins (id, name, version, status, grpc_address, manifest)"
            + " VALUES (?, ?, '1', 'ACTIVE', 'localhost:1', ?::jsonb)",
        plugin,
        name,
        """
        {"apiVersion": "platform.io/v1", "kind": "Plugin",
         "metadata": {"name": "%s", "version": "1"},
         "spec": {"grpc": {"address": "localhost:1"},
                  "permissions": [{"action": "%s", "scope": "TENANT", "description": "Read"}],
                  "capabilities": [{"type": "directory-reader"}]}}
        """
            .formatted(name, action));
    cacheChanges.changedAll(CacheChanges.PLUGINS);
    ActivePlugins others = second.bean(ActivePlugins.class);
    PermissionRegistry permissions = second.bean(PermissionRegistry.class);
    within5Seconds(
        "the other copy to know the plugin",
        () -> others.find(name).isPresent() && permissions.isAvailable(action));

    plugins.disable(plugin);

    within5Seconds(
        "the other copy to drop the plugin",
        () -> others.find(name).isEmpty() && !permissions.isAvailable(action));
    assertTrue(permissions.isKnown(action), "roles keep the permission");
    plugins.delete(plugin);
    within5Seconds("the other copy to forget the permission", () -> !permissions.isKnown(action));
  }

  @Test
  void aChangeThatIsRolledBackIsNotAnnounced() throws Exception {
    List<String> heard = new CopyOnWriteArrayList<>();
    second.bean(CacheChanges.class).onChange("test", heard::add);

    transaction.executeWithoutResult(
        status -> {
          cacheChanges.changed("test", "rolled back");
          status.setRollbackOnly();
        });
    transaction.executeWithoutResult(status -> cacheChanges.changed("test", "committed"));

    within5Seconds("the message", () -> heard.contains("committed"));
    assertFalse(heard.contains("rolled back"));
  }
}
