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
package com.yorel.muxon.controllers;

import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.plugins.PluginManifest.InvalidManifestException;
import com.yorel.muxon.services.plugin.PluginDuplicateException;
import com.yorel.muxon.services.plugin.PluginHealthMonitorService;
import com.yorel.muxon.services.plugin.PluginNotFoundException;
import com.yorel.muxon.services.plugin.PluginRegistrationException;
import com.yorel.muxon.services.plugin.PluginService;
import com.yorel.muxon.services.plugin.PluginView;
import com.yorel.muxon.web.dto.ErrorResponse;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Administration of plugins. */
@RestController
@RequestMapping("/api/v1/admin/plugins")
public class PluginsApiController {

  private final PluginService plugins;
  private final PluginHealthMonitorService health;

  public PluginsApiController(PluginService plugins, PluginHealthMonitorService health) {
    this.plugins = plugins;
    this.health = health;
  }

  /**
   * @param acceptedCapabilities the types that the administrator accepts, as in the manifest
   * @param whenUnavailable ALLOW or REFUSE
   */
  public record PluginSettings(Set<String> acceptedCapabilities, String whenUnavailable) {}

  @PostMapping
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  @SuppressWarnings("unchecked")
  public ResponseEntity<PluginService.Registered> registerPlugin(
      @RequestBody Map<String, Object> body) {
    Object manifest = body.get("manifest");
    PluginService.Registered registered =
        plugins.register(manifest instanceof Map<?, ?> m ? (Map<String, Object>) m : body);
    return ResponseEntity.created(URI.create("/api/v1/admin/plugins/" + registered.plugin().id()))
        .cacheControl(CacheControl.noStore())
        .body(registered);
  }

  @GetMapping
  @RequiresPermission(Permission.Actions.PLUGIN_READ)
  public List<PluginView> listPlugins() {
    return plugins.list();
  }

  @GetMapping("/{pluginId}")
  @RequiresPermission(Permission.Actions.PLUGIN_READ)
  public PluginView getPlugin(@PathVariable UUID pluginId) {
    return plugins.get(pluginId);
  }

  @GetMapping("/{pluginId}/capabilities")
  @RequiresPermission(Permission.Actions.PLUGIN_READ)
  public List<PluginView.Capability> listCapabilities(@PathVariable UUID pluginId) {
    return plugins.get(pluginId).capabilities();
  }

  @PostMapping("/{pluginId}/activate")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public PluginView activatePlugin(
      @PathVariable UUID pluginId, @RequestBody(required = false) PluginSettings settings) {
    Set<String> accepted = settings == null ? null : settings.acceptedCapabilities();
    return plugins.activate(
        pluginId,
        accepted == null ? Set.of() : accepted,
        settings == null ? null : settings.whenUnavailable());
  }

  @PatchMapping("/{pluginId}")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public PluginView updatePlugin(
      @PathVariable UUID pluginId, @RequestBody PluginSettings settings) {
    return plugins.change(pluginId, settings.acceptedCapabilities(), settings.whenUnavailable());
  }

  @PostMapping("/{pluginId}/disable")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public PluginView disablePlugin(@PathVariable UUID pluginId) {
    return plugins.disable(pluginId);
  }

  @DeleteMapping("/{pluginId}")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public ResponseEntity<Void> deletePlugin(@PathVariable UUID pluginId) {
    plugins.delete(pluginId);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/{pluginId}/health-check")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public Map<String, Object> triggerHealthCheck(@PathVariable UUID pluginId) {
    return health.checkNow(pluginId);
  }

  @PostMapping("/{pluginId}/reset-certificates")
  @RequiresPermission(Permission.Actions.PLUGIN_MANAGE)
  public ResponseEntity<PluginView.Certificate> resetCertificates(@PathVariable UUID pluginId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(plugins.resetCertificates(pluginId));
  }

  @ExceptionHandler(InvalidManifestException.class)
  ResponseEntity<ErrorResponse> invalidManifest(InvalidManifestException e) {
    return error(
        e.incomplete() ? HttpStatus.BAD_REQUEST : HttpStatus.UNPROCESSABLE_CONTENT,
        "INVALID_MANIFEST",
        e);
  }

  @ExceptionHandler(PluginRegistrationException.class)
  ResponseEntity<ErrorResponse> refused(PluginRegistrationException e) {
    return error(HttpStatus.UNPROCESSABLE_CONTENT, "PLUGIN_NOT_ACCEPTED", e);
  }

  @ExceptionHandler(PluginDuplicateException.class)
  ResponseEntity<ErrorResponse> duplicate(PluginDuplicateException e) {
    return error(HttpStatus.CONFLICT, "CONFLICT", e);
  }

  @ExceptionHandler(PluginNotFoundException.class)
  ResponseEntity<ErrorResponse> notFound(PluginNotFoundException e) {
    return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", e);
  }

  private static ResponseEntity<ErrorResponse> error(
      HttpStatus status, String code, RuntimeException e) {
    return ResponseEntity.status(status)
        .body(new ErrorResponse(code, e.getMessage(), System.currentTimeMillis()));
  }
}
