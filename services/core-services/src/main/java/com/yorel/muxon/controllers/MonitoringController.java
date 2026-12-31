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
package com.yorel.muxon.controllers;

import com.yorel.muxon.api.MonitoringApi;
import com.yorel.muxon.api.model.Alert;
import com.yorel.muxon.api.model.AlertList;
import com.yorel.muxon.api.model.AlertNotificationSettings;
import com.yorel.muxon.api.model.AlertSeverityLevel;
import com.yorel.muxon.api.model.SystemInstances;
import com.yorel.muxon.api.model.VmMetricSample;
import com.yorel.muxon.api.model.VmMetrics;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.AlertEntity;
import com.yorel.muxon.db.model.AlertNotificationSettingsEntity;
import com.yorel.muxon.providers.usage.VmUsageSample;
import com.yorel.muxon.services.alerts.AlertNotifier;
import com.yorel.muxon.services.alerts.AlertService;
import com.yorel.muxon.services.alerts.AlertSettingsService;
import com.yorel.muxon.services.alerts.AlertSeverity;
import com.yorel.muxon.services.alerts.DeliveryException;
import com.yorel.muxon.services.instances.PlatformInstancesService;
import com.yorel.muxon.services.metrics.VmMetricsService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Alerts and where they are sent (system administrators), and the usage history of a VM. */
@RestController
public class MonitoringController implements MonitoringApi {

  private static final List<String> STATES = List.of("open", "resolved", "all");
  private static final List<String> RANGES = List.of("hour", "day", "week");

  private final AlertService alerts;
  private final AlertSettingsService settings;
  private final AlertNotifier notifier;
  private final VmMetricsService vmMetrics;
  private final PlatformInstancesService instances;

  public MonitoringController(
      AlertService alerts,
      AlertSettingsService settings,
      AlertNotifier notifier,
      VmMetricsService vmMetrics,
      PlatformInstancesService instances) {
    this.alerts = alerts;
    this.settings = settings;
    this.notifier = notifier;
    this.vmMetrics = vmMetrics;
    this.instances = instances;
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<SystemInstances> getSystemInstances() {
    return ResponseEntity.ok(SystemInstancesModels.toApi(instances.current()));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<AlertList> listAlerts(
      String state, AlertSeverityLevel severity, Integer page, Integer perPage) {
    String wanted = state == null ? "open" : state;
    require(STATES, wanted, "state");
    var found =
        alerts.list(
            "all".equals(wanted) ? null : "open".equals(wanted),
            severity == null ? null : AlertSeverity.valueOf(severity.getValue()),
            page == null ? 1 : page,
            perPage == null ? 20 : perPage);
    AlertList list = new AlertList();
    list.setItems(found.getContent().stream().map(MonitoringController::toApi).toList());
    list.setPage(found.getNumber() + 1);
    list.setPerPage(found.getSize());
    list.setTotal(found.getTotalElements());
    return ResponseEntity.ok(list);
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Alert> acknowledgeAlert(UUID alertId) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    String by = authentication == null ? null : authentication.getName();
    return ResponseEntity.ok(toApi(alerts.acknowledge(alertId, by)));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<AlertNotificationSettings> getAlertNotificationSettings() {
    return ResponseEntity.ok(toApi(settings.current()));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<AlertNotificationSettings> updateAlertNotificationSettings(
      AlertNotificationSettings request) {
    return ResponseEntity.ok(
        toApi(
            settings.save(
                Boolean.TRUE.equals(request.getEmailEnabled()),
                request.getEmailRecipients(),
                Boolean.TRUE.equals(request.getWebhookEnabled()),
                request.getWebhookUrl(),
                request.getWebhookSecret(),
                request.getMinimumSeverity() == null
                    ? AlertSeverity.WARNING
                    : AlertSeverity.valueOf(request.getMinimumSeverity().getValue()))));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_SETTINGS)
  public ResponseEntity<Void> sendTestAlert() {
    try {
      notifier.sendTest();
    } catch (DeliveryException e) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
    }
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.VM_READ)
  public ResponseEntity<VmMetrics> getVmMetrics(UUID tenantId, UUID vmId, String range) {
    String wanted = range == null ? "hour" : range;
    require(RANGES, wanted, "range");
    VmMetrics metrics = new VmMetrics();
    metrics.setRange(wanted);
    metrics.setSamples(
        vmMetrics.read(tenantId, vmId, wanted).stream().map(MonitoringController::toApi).toList());
    return ResponseEntity.ok(metrics);
  }

  private static void require(List<String> allowed, String value, String name) {
    if (!allowed.contains(value)) {
      throw new IllegalArgumentException(name + " must be one of " + String.join(", ", allowed));
    }
  }

  private static Alert toApi(AlertEntity entity) {
    Alert alert = new Alert();
    alert.setId(entity.getId());
    alert.setRule(entity.getRule());
    alert.setSeverity(AlertSeverityLevel.fromValue(entity.getSeverity()));
    alert.setResourceType(entity.getResourceType());
    alert.setResourceId(entity.getResourceId());
    alert.setResourceName(entity.getResourceName());
    alert.setMessage(entity.getMessage());
    alert.setOpenedAt(time(entity.getOpenedAt()));
    alert.setResolvedAt(time(entity.getResolvedAt()));
    alert.setAcknowledgedAt(time(entity.getAcknowledgedAt()));
    alert.setAcknowledgedBy(entity.getAcknowledgedBy());
    return alert;
  }

  private static AlertNotificationSettings toApi(AlertNotificationSettingsEntity entity) {
    AlertNotificationSettings result = new AlertNotificationSettings();
    result.setEmailEnabled(entity.isEmailEnabled());
    result.setEmailRecipients(AlertSettingsService.recipients(entity));
    result.setWebhookEnabled(entity.isWebhookEnabled());
    result.setWebhookUrl(entity.getWebhookUrl());
    result.setWebhookSecretSet(entity.getWebhookSecret() != null);
    result.setMinimumSeverity(AlertSeverityLevel.fromValue(entity.getMinimumSeverity()));
    return result;
  }

  private static VmMetricSample toApi(VmUsageSample sample) {
    VmMetricSample result = new VmMetricSample();
    result.setTime(time(sample.time()));
    result.setCpuPercent(sample.cpuPercent());
    result.setMemoryUsedBytes(sample.memoryUsedBytes());
    result.setMemoryTotalBytes(sample.memoryTotalBytes());
    result.setNetworkInBytesPerSecond(sample.networkInBytesPerSecond());
    result.setNetworkOutBytesPerSecond(sample.networkOutBytesPerSecond());
    result.setDiskReadBytesPerSecond(sample.diskReadBytesPerSecond());
    result.setDiskWriteBytesPerSecond(sample.diskWriteBytesPerSecond());
    return result;
  }

  private static OffsetDateTime time(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
