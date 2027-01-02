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

import com.yorel.muxon.auth.RoleRegistry;
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.grpc.plugin.v1.PluginEmailServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.SendEmailRequest;
import com.yorel.muxon.grpc.plugin.v1.SendEmailResponse;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginManifest.DeclaredPermission;
import com.yorel.muxon.services.SmtpMailer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Sends emails for plugins with {@code email-sender}. A plugin never learns an address. */
@Component
class PluginEmails extends PluginEmailServiceGrpc.PluginEmailServiceImplBase
    implements PluginHostModule {

  static final int MAX_PER_HOUR = 500;
  private static final int MAX_FAILURES_IN_A_ROW = 3;
  private static final int MAX_BODY = 20_000;
  private static final int MAX_SUBJECT = 200;
  private static final Logger log = LoggerFactory.getLogger(PluginEmails.class);

  private final JdbcTemplate db;
  private final TransactionTemplate transaction;
  private final RoleRegistry roles;
  private final SystemSettingsRepository settings;
  private final SmtpMailer mailer;

  PluginEmails(
      JdbcTemplate db,
      PlatformTransactionManager transactions,
      RoleRegistry roles,
      SystemSettingsRepository settings,
      SmtpMailer mailer) {
    this.db = db;
    this.transaction = new TransactionTemplate(transactions);
    this.roles = roles;
    this.settings = settings;
    this.mailer = mailer;
  }

  @Override
  public String capability() {
    return PluginManifest.EMAIL;
  }

  @Override
  public void sendEmail(SendEmailRequest request, StreamObserver<SendEmailResponse> answer) {
    try {
      answer.onNext(send(PluginCaller.current(), request));
      answer.onCompleted();
    } catch (StatusRuntimeException e) {
      answer.onError(e);
    }
  }

  private record Binding(String email, String role) {}

  private SendEmailResponse send(ActivePlugin plugin, SendEmailRequest request) {
    UUID tenant = check(plugin, request);
    SystemSettingsEntity smtp = settings.findSystemSettings().orElse(null);
    if (smtp == null
        || smtp.getSmtpHost() == null
        || smtp.getSmtpHost().isBlank()
        || Boolean.FALSE.equals(smtp.getSmtpEnabled())) {
      throw failure(Status.FAILED_PRECONDITION, "Email is not set up in Muxon");
    }
    List<String> addresses = holders(request.getPermission(), tenant);
    SendEmailResponse earlier = reserve(plugin.name(), request.getOperationId(), addresses.size());
    if (earlier != null) {
      return earlier;
    }
    return deliver(plugin, request, smtp, addresses);
  }

  /** Returns the tenant, or null for the system scope. */
  private static UUID check(ActivePlugin plugin, SendEmailRequest request) {
    if (request.getOperationId().isBlank()
        || request.getSubject().isBlank()
        || request.getBody().isBlank()) {
      throw failure(Status.INVALID_ARGUMENT, "operation_id, subject and body are needed");
    }
    if (request.getSubject().length() > MAX_SUBJECT || request.getBody().length() > MAX_BODY) {
      throw failure(
          Status.INVALID_ARGUMENT,
          "The subject can have %d characters, and the body %d".formatted(MAX_SUBJECT, MAX_BODY));
    }
    DeclaredPermission permission =
        plugin.manifest().permissions().stream()
            .filter(p -> p.action().equals(request.getPermission()))
            .findFirst()
            .orElseThrow(
                () ->
                    failure(
                        Status.PERMISSION_DENIED,
                        "'%s' is not a permission of this plugin"
                            .formatted(request.getPermission())));
    if (permission.tenantScope() == request.getTenantId().isEmpty()) {
      throw failure(
          Status.INVALID_ARGUMENT,
          permission.tenantScope()
              ? "This permission needs a tenant_id"
              : "This permission is not in a tenant");
    }
    try {
      return permission.tenantScope() ? UUID.fromString(request.getTenantId()) : null;
    } catch (IllegalArgumentException e) {
      throw failure(Status.INVALID_ARGUMENT, "tenant_id is not an ID");
    }
  }

  private List<String> holders(String permission, UUID tenant) {
    String scope =
        tenant == null
            ? "upper(scope_type) = 'SYSTEM'"
            : "(upper(scope_type) = 'TENANT_GLOBAL'"
                + " OR (upper(scope_type) = 'TENANT' AND scope_id = ?))";
    List<Binding> bindings =
        db.query(
            "SELECT DISTINCT email, role_name FROM user_role_bindings WHERE email <> ''"
                + " AND subject_type <> 'SERVICE_ACCOUNT'"
                + " AND (expires_at IS NULL OR expires_at > now()) AND "
                + scope,
            (row, i) -> new Binding(row.getString("email"), row.getString("role_name")),
            tenant == null ? new Object[0] : new Object[] {tenant});
    TreeSet<String> addresses = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    bindings.stream()
        .filter(b -> roles.getActionsForRole(b.role()).contains(permission))
        .map(Binding::email)
        .forEach(addresses::add);
    return List.copyOf(addresses);
  }

  /** Returns the result of an earlier call with this ID, or null when the emails go out now. */
  private SendEmailResponse reserve(String plugin, String operation, int recipients) {
    return transaction.execute(
        status -> {
          db.query(
              "SELECT pg_advisory_xact_lock(hashtext('plugin-emails:' || ?))", row -> {}, plugin);
          List<SendEmailResponse> earlier =
              db.query(
                  "SELECT sent, failed FROM plugin_emails"
                      + " WHERE plugin_name = ? AND operation_id = ?",
                  (row, i) -> response(row.getInt("sent"), row.getInt("failed")),
                  plugin,
                  operation);
          if (!earlier.isEmpty()) {
            return earlier.getFirst();
          }
          int lastHour =
              db.queryForObject(
                  "SELECT COALESCE(sum(recipients), 0) FROM plugin_emails"
                      + " WHERE plugin_name = ? AND created_at > now() - interval '1 hour'",
                  Integer.class,
                  plugin);
          if (lastHour + recipients > MAX_PER_HOUR) {
            throw failure(
                Status.RESOURCE_EXHAUSTED,
                "A plugin can send %d emails in an hour".formatted(MAX_PER_HOUR));
          }
          db.update(
              "INSERT INTO plugin_emails (plugin_name, operation_id, recipients) VALUES (?, ?, ?)",
              plugin,
              operation,
              recipients);
          return null;
        });
  }

  private SendEmailResponse deliver(
      ActivePlugin plugin,
      SendEmailRequest request,
      SystemSettingsEntity smtp,
      List<String> addresses) {
    String body =
        request.getBody().stripTrailing()
            + "\n\n-- \nSent by the plugin "
            + plugin.manifest().displayName()
            + " of Muxon\n";
    int sent = 0;
    int failed = 0;
    int inARow = 0;
    String problem = null;
    for (String address : addresses) {
      if (inARow >= MAX_FAILURES_IN_A_ROW) {
        // The server is down. Each further try would only wait for its time limit.
        failed++;
        continue;
      }
      try {
        mailer.send(smtp, address, "[Muxon] " + request.getSubject(), body);
        sent++;
        inARow = 0;
      } catch (RuntimeException e) {
        failed++;
        inARow++;
        problem = e.getMessage();
        log.warn("An email of the plugin {} was not sent: {}", plugin.name(), problem);
      }
    }
    if (sent == 0 && failed > 0) {
      // Nobody got it, so the plugin can try again with the same ID.
      db.update(
          "DELETE FROM plugin_emails WHERE plugin_name = ? AND operation_id = ?",
          plugin.name(),
          request.getOperationId());
      throw failure(Status.UNAVAILABLE, "No email could be sent");
    }
    db.update(
        "UPDATE plugin_emails SET sent = ?, failed = ? WHERE plugin_name = ? AND operation_id = ?",
        sent,
        failed,
        plugin.name(),
        request.getOperationId());
    return response(sent, failed);
  }

  private static SendEmailResponse response(int sent, int failed) {
    return SendEmailResponse.newBuilder().setSent(sent).setFailed(failed).build();
  }

  private static StatusRuntimeException failure(Status status, String message) {
    return status.withDescription(message).asRuntimeException();
  }
}
