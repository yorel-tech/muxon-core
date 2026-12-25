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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.AlertEntity;
import com.yorel.muxon.db.model.AlertNotificationEntity;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationRepository;
import com.yorel.muxon.db.repository.AlertRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AlertServiceTest {

  private final Map<UUID, AlertEntity> alerts = new LinkedHashMap<>();
  private final List<AlertNotificationEntity> queued = new ArrayList<>();
  private final AlertNotificationSettingsEntity settings = new AlertNotificationSettingsEntity();
  private final UUID node = UUID.randomUUID();
  private final Instant now = Instant.parse("2026-01-01T00:00:00Z");
  private AlertService service;

  @BeforeEach
  void setUp() {
    AlertRepository repository = mock(AlertRepository.class);
    when(repository.findByResolvedAtIsNull())
        .thenAnswer(
            call -> alerts.values().stream().filter(a -> a.getResolvedAt() == null).toList());
    when(repository.save(any()))
        .thenAnswer(
            call -> {
              AlertEntity alert = call.getArgument(0);
              alerts.put(alert.getId(), alert);
              return alert;
            });
    when(repository.findById(any()))
        .thenAnswer(call -> Optional.ofNullable(alerts.get(call.<UUID>getArgument(0))));
    AlertNotificationRepository notifications = mock(AlertNotificationRepository.class);
    when(notifications.save(any()))
        .thenAnswer(
            call -> {
              queued.add(call.getArgument(0));
              return call.getArgument(0);
            });
    when(notifications.findByAlertId(any()))
        .thenAnswer(
            call ->
                queued.stream().filter(n -> n.getAlertId().equals(call.getArgument(0))).toList());
    AlertSettingsService settingsService = mock(AlertSettingsService.class);
    when(settingsService.current()).thenReturn(settings);
    settings.setMinimumSeverity("WARNING");
    service = new AlertService(repository, notifications, settingsService);
  }

  private AlertCondition condition(AlertRule rule, AlertSeverity severity, String message) {
    return AlertCondition.of(rule, severity, "NODE", node, "pve1", message);
  }

  private List<String> events() {
    return queued.stream().map(n -> n.getEvent() + " " + n.getChannel()).toList();
  }

  private AlertEntity only() {
    assertEquals(1, alerts.size());
    return alerts.values().iterator().next();
  }

  @Test
  void aConditionOpensOneAlertHoweverOftenItIsSeen() {
    AlertCondition down = condition(AlertRule.NODE_DOWN, AlertSeverity.CRITICAL, "down");
    service.reconcile(List.of(down), now);
    service.reconcile(List.of(down), now.plusSeconds(60));

    assertEquals("NODE_DOWN", only().getRule());
    assertEquals(now, only().getUpdatedAt());
    assertNull(only().getResolvedAt());
    assertEquals(List.of(), events());
  }

  @Test
  void openingAndResolvingAreSentToTheEnabledChannels() {
    settings.setEmailEnabled(true);
    settings.setWebhookEnabled(true);
    service.reconcile(List.of(condition(AlertRule.NODE_DOWN, AlertSeverity.CRITICAL, "down")), now);
    service.reconcile(List.of(), now.plusSeconds(60));

    assertEquals(now.plusSeconds(60), only().getResolvedAt());
    assertEquals(
        List.of("OPENED EMAIL", "OPENED WEBHOOK", "RESOLVED EMAIL", "RESOLVED WEBHOOK"), events());
  }

  @Test
  void anEscalationIsSentAndNeedsANewAcknowledgement() {
    settings.setWebhookEnabled(true);
    settings.setMinimumSeverity("CRITICAL");
    service.reconcile(
        List.of(condition(AlertRule.CLUSTER_STORAGE_HIGH, AlertSeverity.WARNING, "86%")), now);
    service.acknowledge(only().getId(), "ada");
    assertEquals(List.of(), events());

    service.reconcile(
        List.of(condition(AlertRule.CLUSTER_STORAGE_HIGH, AlertSeverity.CRITICAL, "96%")), now);

    assertEquals("CRITICAL", only().getSeverity());
    assertEquals("96%", only().getMessage());
    assertNull(only().getAcknowledgedAt());
    assertEquals(List.of("ESCALATED WEBHOOK"), events());
  }

  @Test
  void aChannelThatWasNeverToldIsNotToldOfTheEnd() {
    service.reconcile(List.of(condition(AlertRule.NODE_DOWN, AlertSeverity.CRITICAL, "down")), now);
    settings.setEmailEnabled(true);
    service.reconcile(List.of(), now);
    assertEquals(List.of(), events());
  }

  @Test
  void aFailedJobThatAgesOutIsNotAnnouncedAsResolved() {
    settings.setEmailEnabled(true);
    service.reconcile(
        List.of(condition(AlertRule.JOB_FAILED, AlertSeverity.WARNING, "failed")), now);
    service.reconcile(List.of(), now);
    assertNotNull(only().getResolvedAt());
    assertEquals(List.of("OPENED EMAIL"), events());
  }

  @Test
  void acknowledgingKeepsTheFirstPersonAndRefusesResolvedAndUnknownAlerts() {
    service.reconcile(List.of(condition(AlertRule.NODE_DOWN, AlertSeverity.CRITICAL, "down")), now);
    UUID id = only().getId();
    service.acknowledge(id, "ada");
    service.acknowledge(id, "grace");
    assertEquals("ada", only().getAcknowledgedBy());

    service.reconcile(List.of(), now);
    assertThrows(IllegalStateException.class, () -> service.acknowledge(id, "ada"));
    assertThrows(
        EntityNotFoundException.class, () -> service.acknowledge(UUID.randomUUID(), "ada"));
  }
}
