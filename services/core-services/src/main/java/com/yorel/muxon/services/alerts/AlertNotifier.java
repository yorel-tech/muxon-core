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
package com.yorel.muxon.services.alerts;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.db.model.AlertEntity;
import com.yorel.muxon.db.model.AlertNotificationEntity;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationRepository;
import com.yorel.muxon.db.repository.AlertRepository;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.services.SmtpMailer;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Sends the queued notifications. No transaction is open while a receiver is being called. */
@Service
public class AlertNotifier {

  static final String EMAIL = "EMAIL";
  static final String WEBHOOK = "WEBHOOK";
  static final int MAX_ATTEMPTS = 5;

  private static final Logger log = LoggerFactory.getLogger(AlertNotifier.class);

  private final AlertNotificationRepository notifications;
  private final AlertRepository alerts;
  private final SystemSettingsRepository systemSettings;
  private final AlertSettingsService settingsService;
  private final SmtpMailer mailer;
  private final WebhookSender webhooks;
  private final ObjectMapper json;

  public AlertNotifier(
      AlertNotificationRepository notifications,
      AlertRepository alerts,
      SystemSettingsRepository systemSettings,
      AlertSettingsService settingsService,
      SmtpMailer mailer,
      WebhookSender webhooks,
      ObjectMapper json) {
    this.notifications = notifications;
    this.alerts = alerts;
    this.systemSettings = systemSettings;
    this.settingsService = settingsService;
    this.mailer = mailer;
    this.webhooks = webhooks;
    this.json = json;
  }

  /** Tries every queued notification once. One that fails is tried again on the next call. */
  public void sendPending() {
    List<AlertNotificationEntity> pending =
        notifications.findTop50ByStatusOrderByCreatedAtAsc("PENDING");
    if (pending.isEmpty()) {
      return;
    }
    AlertNotificationSettingsEntity settings = settingsService.current();
    for (AlertNotificationEntity notification : pending) {
      AlertEntity alert = alerts.findById(notification.getAlertId()).orElse(null);
      if (alert == null) {
        continue;
      }
      try {
        send(settings, notification.getChannel(), notification.getEvent(), alert);
        notification.setStatus("SENT");
        notification.setLastError(null);
      } catch (RuntimeException e) {
        notification.setAttempts(notification.getAttempts() + 1);
        notification.setLastError(reason(e));
        if (notification.getAttempts() >= MAX_ATTEMPTS) {
          notification.setStatus("FAILED");
        }
        log.warn(
            "Alert {} was not sent by {}: {}", alert.getId(), notification.getChannel(), reason(e));
      }
      notifications.save(notification);
    }
  }

  /**
   * Sends a made-up alert to every enabled channel.
   *
   * @throws DeliveryException naming the channel that failed
   */
  public void sendTest() {
    AlertNotificationSettingsEntity settings = settingsService.current();
    if (!settings.isEmailEnabled() && !settings.isWebhookEnabled()) {
      throw new IllegalStateException("Enable email or the webhook before sending a test");
    }
    AlertEntity alert = new AlertEntity();
    alert.setSeverity(AlertSeverity.WARNING.name());
    alert.setRule("TEST");
    alert.setResourceType("SYSTEM");
    alert.setResourceName("Muxon");
    alert.setMessage("This is a test alert from Muxon. Your alert settings are working.");
    alert.setOpenedAt(Instant.now());
    if (settings.isEmailEnabled()) {
      test(settings, EMAIL, alert);
    }
    if (settings.isWebhookEnabled()) {
      test(settings, WEBHOOK, alert);
    }
  }

  private void test(AlertNotificationSettingsEntity settings, String channel, AlertEntity alert) {
    try {
      send(settings, channel, "TEST", alert);
    } catch (RuntimeException e) {
      throw new DeliveryException((EMAIL.equals(channel) ? "Email: " : "Webhook: ") + reason(e));
    }
  }

  private void send(
      AlertNotificationSettingsEntity settings, String channel, String event, AlertEntity alert) {
    if (EMAIL.equals(channel)) {
      email(settings, event, alert);
    } else {
      webhook(settings, event, alert);
    }
  }

  private void email(AlertNotificationSettingsEntity settings, String event, AlertEntity alert) {
    SystemSettingsEntity smtp =
        systemSettings
            .findSystemSettings()
            .orElseThrow(() -> new DeliveryException("No SMTP server is saved"));
    if (Boolean.FALSE.equals(smtp.getSmtpEnabled())) {
      throw new DeliveryException("Email is turned off in the system settings");
    }
    String state =
        switch (event) {
          case "RESOLVED" -> "Resolved";
          case "ESCALATED" -> "Now " + alert.getSeverity().toLowerCase();
          default -> alert.getSeverity().equals("CRITICAL") ? "Critical" : "Warning";
        };
    String subject = "[Muxon] %s: %s".formatted(state, alert.getMessage());
    if (subject.length() > 200) {
      subject = subject.substring(0, 197) + "...";
    }
    String body =
        "%s\n\nSeverity: %s\nResource: %s %s\nOpened: %s\n%s"
            .formatted(
                alert.getMessage(),
                alert.getSeverity(),
                alert.getResourceType(),
                alert.getResourceName(),
                alert.getOpenedAt(),
                alert.getResolvedAt() == null ? "" : "Resolved: " + alert.getResolvedAt() + "\n");
    List<String> recipients = AlertSettingsService.recipients(settings);
    if (recipients.isEmpty()) {
      throw new DeliveryException("No email recipient is set");
    }
    for (String recipient : recipients) {
      mailer.send(smtp, recipient, subject, body);
    }
  }

  private void webhook(AlertNotificationSettingsEntity settings, String event, AlertEntity alert) {
    if (settings.getWebhookUrl() == null) {
      throw new DeliveryException("No webhook URL is set");
    }
    String name = "alert." + event.toLowerCase();
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("id", alert.getId());
    details.put("rule", alert.getRule());
    details.put("severity", alert.getSeverity());
    details.put("resourceType", alert.getResourceType());
    details.put("resourceId", alert.getResourceId());
    details.put("resourceName", alert.getResourceName());
    details.put("message", alert.getMessage());
    details.put("openedAt", String.valueOf(alert.getOpenedAt()));
    details.put(
        "resolvedAt", alert.getResolvedAt() == null ? null : String.valueOf(alert.getResolvedAt()));
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("event", name);
    payload.put("alert", details);
    String secret =
        settings.getWebhookSecret() == null
            ? null
            : EncryptionUtil.decrypt(settings.getWebhookSecret());
    webhooks.send(settings.getWebhookUrl(), secret, name, json.writeValueAsString(payload));
  }

  private static String reason(RuntimeException e) {
    if (e instanceof ResponseStatusException status && status.getReason() != null) {
      return status.getReason();
    }
    return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
  }
}
