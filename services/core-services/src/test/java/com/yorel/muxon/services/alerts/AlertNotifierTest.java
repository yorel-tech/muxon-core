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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.model.AlertEntity;
import com.yorel.muxon.db.model.AlertNotificationEntity;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.model.SystemSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationRepository;
import com.yorel.muxon.db.repository.AlertRepository;
import com.yorel.muxon.db.repository.SystemSettingsRepository;
import com.yorel.muxon.services.SmtpMailer;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class AlertNotifierTest {

  private final AlertNotificationRepository notifications = mock(AlertNotificationRepository.class);
  private final SmtpMailer mailer = mock(SmtpMailer.class);
  private final WebhookSender webhooks = mock(WebhookSender.class);
  private final AlertNotificationSettingsEntity settings = new AlertNotificationSettingsEntity();
  private final SystemSettingsEntity smtp = new SystemSettingsEntity();
  private final AlertEntity alert = new AlertEntity();
  private AlertNotifier notifier;

  @BeforeEach
  void setUp() {
    alert.setId(UUID.randomUUID());
    alert.setSeverity("CRITICAL");
    alert.setMessage("Node pve1 is down");
    AlertRepository alerts = mock(AlertRepository.class);
    when(alerts.findById(alert.getId())).thenReturn(Optional.of(alert));
    SystemSettingsRepository system = mock(SystemSettingsRepository.class);
    when(system.findSystemSettings()).thenReturn(Optional.of(smtp));
    AlertSettingsService settingsService = mock(AlertSettingsService.class);
    when(settingsService.current()).thenReturn(settings);
    settings.setEmailRecipients("a@example.com,b@example.com");
    settings.setWebhookUrl("https://a.example/hook");
    notifier =
        new AlertNotifier(
            notifications, alerts, system, settingsService, mailer, webhooks, new ObjectMapper());
  }

  private AlertNotificationEntity queued(String channel) {
    AlertNotificationEntity notification = new AlertNotificationEntity();
    notification.setAlertId(alert.getId());
    notification.setChannel(channel);
    notification.setEvent("OPENED");
    notification.setStatus("PENDING");
    when(notifications.findTop50ByStatusOrderByCreatedAtAsc("PENDING"))
        .thenReturn(List.of(notification));
    return notification;
  }

  @Test
  void mailsEveryRecipient() {
    AlertNotificationEntity notification = queued("EMAIL");
    notifier.sendPending();

    assertEquals("SENT", notification.getStatus());
    for (String to : List.of("a@example.com", "b@example.com")) {
      verify(mailer).send(eq(smtp), eq(to), eq("[Muxon] Critical: Node pve1 is down"), anyString());
    }
  }

  @Test
  void doesNotMailWhileEmailIsTurnedOff() {
    smtp.setSmtpEnabled(false);
    AlertNotificationEntity notification = queued("EMAIL");
    notifier.sendPending();

    assertEquals("PENDING", notification.getStatus());
    assertEquals("Email is turned off in the system settings", notification.getLastError());
    verify(mailer, never()).send(any(), any(), any(), any());
  }

  @Test
  void givesUpAfterFiveTries() {
    doThrow(new DeliveryException("The webhook answered with status 500"))
        .when(webhooks)
        .send(anyString(), isNull(), eq("alert.opened"), anyString());
    AlertNotificationEntity notification = queued("WEBHOOK");

    for (int i = 0; i < AlertNotifier.MAX_ATTEMPTS; i++) {
      assertEquals("PENDING", notification.getStatus());
      notifier.sendPending();
    }

    assertEquals("FAILED", notification.getStatus());
    assertEquals("The webhook answered with status 500", notification.getLastError());
    verify(webhooks, times(5)).send(anyString(), isNull(), anyString(), anyString());
  }

  @Test
  void theTestNamesTheChannelThatFailed() {
    assertThrows(IllegalStateException.class, notifier::sendTest);
    settings.setWebhookEnabled(true);
    doThrow(new DeliveryException("no")).when(webhooks).send(any(), any(), any(), any());
    DeliveryException failure = assertThrows(DeliveryException.class, notifier::sendTest);
    assertTrue(failure.getMessage().startsWith("Webhook: "), failure.getMessage());
  }
}
