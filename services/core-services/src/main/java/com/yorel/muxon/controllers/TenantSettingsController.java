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

import com.yorel.muxon.api.TenantSettingsApi;
import com.yorel.muxon.api.model.AppearanceSettings;
import com.yorel.muxon.api.model.GeneralSettings;
import com.yorel.muxon.api.model.SchemasIdpSettings;
import com.yorel.muxon.api.model.SchemasNotificationSettings;
import com.yorel.muxon.api.model.SecuritySettings;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.services.SystemSettingsService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller for tenant settings management. Tenant settings are read-only for IdP settings
 * (system IdP is shared).
 */
@RestController
public class TenantSettingsController implements TenantSettingsApi {

  @Autowired private SystemSettingsService settingsService;

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<AppearanceSettings> getTenantAppearanceSettings(
      @NotNull @PathVariable UUID tenantId) {
    return ResponseEntity.ok(settingsService.getAppearanceSettings(tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<GeneralSettings> getTenantGeneralSettings(
      @NotNull @PathVariable UUID tenantId) {
    return ResponseEntity.ok(settingsService.getGeneralSettings(tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SchemasNotificationSettings> getTenantNotificationSettings(
      @NotNull @PathVariable UUID tenantId) {
    return ResponseEntity.ok(settingsService.getNotificationSettings(tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SecuritySettings> getTenantSecuritySettings(
      @NotNull @PathVariable UUID tenantId) {
    return ResponseEntity.ok(settingsService.getSecuritySettings(tenantId));
  }

  /**
   * Get IdP settings for a tenant. Returns system IdP settings with masked secrets (read-only).
   * Tenants cannot modify IdP settings.
   */
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SchemasIdpSettings> getTenantIdpSettings(
      @NotNull @PathVariable UUID tenantId) {
    return ResponseEntity.ok(settingsService.getIdpSettings(tenantId));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<AppearanceSettings> patchTenantAppearanceSettings(
      @NotNull @PathVariable UUID tenantId,
      @Valid @RequestBody AppearanceSettings appearanceSettings) {
    return ResponseEntity.ok(
        settingsService.updateAppearanceSettings(tenantId, appearanceSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<GeneralSettings> patchTenantGeneralSettings(
      @NotNull @PathVariable UUID tenantId, @Valid @RequestBody GeneralSettings generalSettings) {
    return ResponseEntity.ok(settingsService.updateGeneralSettings(tenantId, generalSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SchemasNotificationSettings> patchTenantNotificationSettings(
      @NotNull @PathVariable UUID tenantId,
      @Valid @RequestBody SchemasNotificationSettings schemasNotificationSettings) {
    return ResponseEntity.ok(
        settingsService.updateNotificationSettings(tenantId, schemasNotificationSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SecuritySettings> patchTenantSecuritySettings(
      @NotNull @PathVariable UUID tenantId, @Valid @RequestBody SecuritySettings securitySettings) {
    return ResponseEntity.ok(settingsService.updateSecuritySettings(tenantId, securitySettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<AppearanceSettings> updateTenantAppearanceSettings(
      @NotNull @PathVariable UUID tenantId,
      @Valid @RequestBody AppearanceSettings appearanceSettings) {
    return ResponseEntity.ok(
        settingsService.updateAppearanceSettings(tenantId, appearanceSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<GeneralSettings> updateTenantGeneralSettings(
      @NotNull @PathVariable UUID tenantId, @Valid @RequestBody GeneralSettings generalSettings) {
    return ResponseEntity.ok(settingsService.updateGeneralSettings(tenantId, generalSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SchemasNotificationSettings> updateTenantNotificationSettings(
      @NotNull @PathVariable UUID tenantId,
      @Valid @RequestBody SchemasNotificationSettings schemasNotificationSettings) {
    return ResponseEntity.ok(
        settingsService.updateNotificationSettings(tenantId, schemasNotificationSettings));
  }

  @Override
  @RequiresPermission(Permission.Actions.TENANT_SETTINGS)
  public ResponseEntity<SecuritySettings> updateTenantSecuritySettings(
      @NotNull @PathVariable UUID tenantId, @Valid @RequestBody SecuritySettings securitySettings) {
    return ResponseEntity.ok(settingsService.updateSecuritySettings(tenantId, securitySettings));
  }
}
