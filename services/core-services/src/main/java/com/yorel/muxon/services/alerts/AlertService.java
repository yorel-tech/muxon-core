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

import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.AlertEntity;
import com.yorel.muxon.db.model.AlertNotificationEntity;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.db.repository.AlertNotificationRepository;
import com.yorel.muxon.db.repository.AlertRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Opens and resolves alerts so that they match what is wrong, and lists them. */
@Service
public class AlertService {

  private final AlertRepository alerts;
  private final AlertNotificationRepository notifications;
  private final AlertSettingsService settingsService;

  public AlertService(
      AlertRepository alerts,
      AlertNotificationRepository notifications,
      AlertSettingsService settingsService) {
    this.alerts = alerts;
    this.notifications = notifications;
    this.settingsService = settingsService;
  }

  /**
   * Opens an alert for every new condition, updates the alerts whose condition holds and resolves
   * the others. Queues the notifications that follow from it.
   */
  @Transactional
  public void reconcile(List<AlertCondition> conditions, Instant now) {
    AlertNotificationSettingsEntity settings = settingsService.current();
    Map<String, AlertEntity> open =
        alerts.findByResolvedAtIsNull().stream()
            .collect(Collectors.toMap(AlertEntity::getAlertKey, Function.identity()));

    for (AlertCondition condition : conditions) {
      AlertEntity alert = open.remove(condition.key());
      if (alert == null) {
        alert = new AlertEntity();
        alert.setId(UUID.randomUUID());
        alert.setAlertKey(condition.key());
        alert.setRule(condition.rule().name());
        alert.setResourceType(condition.resourceType());
        alert.setResourceId(condition.resourceId());
        alert.setOpenedAt(now);
        apply(alert, condition, now);
        alerts.save(alert);
        queue(alert, "OPENED", channels(settings, condition.severity()), now);
      } else {
        boolean escalated =
            condition.severity().compareTo(AlertSeverity.valueOf(alert.getSeverity())) > 0;
        boolean changed =
            !alert.getSeverity().equals(condition.severity().name())
                || !alert.getMessage().equals(condition.message());
        if (changed) {
          apply(alert, condition, now);
          alerts.save(alert);
        }
        if (escalated) {
          // A new severity needs a new acknowledgement.
          alert.setAcknowledgedAt(null);
          alert.setAcknowledgedBy(null);
          queue(alert, "ESCALATED", channels(settings, condition.severity()), now);
        }
      }
    }

    for (AlertEntity alert : open.values()) {
      alert.setResolvedAt(now);
      alert.setUpdatedAt(now);
      alerts.save(alert);
      // A failed job also leaves the list when it is merely old, which resolves nothing.
      if (!AlertRule.JOB_FAILED.name().equals(alert.getRule())) {
        // Whoever was told that it opened is told that it ended.
        List<String> told =
            notifications.findByAlertId(alert.getId()).stream()
                .map(AlertNotificationEntity::getChannel)
                .distinct()
                .filter(channels(settings, AlertSeverity.CRITICAL)::contains)
                .toList();
        queue(alert, "RESOLVED", told, now);
      }
    }
  }

  private static void apply(AlertEntity alert, AlertCondition condition, Instant now) {
    alert.setSeverity(condition.severity().name());
    alert.setResourceName(condition.resourceName());
    alert.setMessage(condition.message());
    alert.setUpdatedAt(now);
  }

  private static List<String> channels(
      AlertNotificationSettingsEntity settings, AlertSeverity severity) {
    List<String> channels = new ArrayList<>();
    if (severity.compareTo(AlertSeverity.valueOf(settings.getMinimumSeverity())) < 0) {
      return channels;
    }
    if (settings.isEmailEnabled()) {
      channels.add(AlertNotifier.EMAIL);
    }
    if (settings.isWebhookEnabled()) {
      channels.add(AlertNotifier.WEBHOOK);
    }
    return channels;
  }

  private void queue(AlertEntity alert, String event, List<String> channels, Instant now) {
    for (String channel : channels) {
      AlertNotificationEntity notification = new AlertNotificationEntity();
      notification.setId(UUID.randomUUID());
      notification.setAlertId(alert.getId());
      notification.setEvent(event);
      notification.setChannel(channel);
      notification.setStatus("PENDING");
      notification.setCreatedAt(now);
      notifications.save(notification);
    }
  }

  /**
   * @param open true for open alerts, false for resolved ones, null for both
   * @param severity null for every severity
   * @param page 1-based
   */
  @Transactional(readOnly = true)
  public Page<AlertEntity> list(Boolean open, AlertSeverity severity, int page, int perPage) {
    return alerts.search(
        open,
        severity == null ? null : severity.name(),
        PageRequest.of(
            Math.max(page, 1) - 1,
            Math.min(Math.max(perPage, 1), 100),
            Sort.by(Sort.Order.desc("openedAt"), Sort.Order.asc("id"))));
  }

  /** Records that someone has seen the alert. It stays open until its condition ends. */
  @Transactional
  public AlertEntity acknowledge(UUID alertId, String by) {
    AlertEntity alert =
        alerts.findById(alertId).orElseThrow(() -> new EntityNotFoundException("Alert not found"));
    if (alert.getResolvedAt() != null) {
      throw new IllegalStateException("The alert is already resolved");
    }
    if (alert.getAcknowledgedAt() == null) {
      alert.setAcknowledgedAt(Instant.now());
      alert.setAcknowledgedBy(by);
    }
    return alert;
  }
}
