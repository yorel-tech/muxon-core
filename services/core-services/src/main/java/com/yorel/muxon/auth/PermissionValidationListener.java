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
package com.yorel.muxon.auth;

import com.yorel.muxon.controllers.PluginApiController;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Fails startup if any API handler lacks exactly one authorization marker or references an unknown
 * permission action.
 *
 * <p>Set {@code muxon.authz.validation.fail-on-error=false} to log the violations instead of
 * failing. This is an emergency escape hatch only: unmarked handlers are still denied at runtime by
 * {@link PermissionInterceptor}.
 */
@Component
public class PermissionValidationListener implements ApplicationListener<ContextRefreshedEvent> {

  private static final Logger log = LoggerFactory.getLogger(PermissionValidationListener.class);

  /** Handlers whose path starts with this prefix must carry an authorization marker. */
  public static final String API_PREFIX = "/api/";

  private final PermissionRegistry permissionRegistry;
  private final boolean failOnError;

  public PermissionValidationListener(
      PermissionRegistry permissionRegistry,
      @Value("${muxon.authz.validation.fail-on-error:true}") boolean failOnError) {
    this.permissionRegistry = permissionRegistry;
    this.failOnError = failOnError;
  }

  @Override
  public void onApplicationEvent(ContextRefreshedEvent event) {
    if (event.getApplicationContext().getParent() != null) {
      return; // validate once, in the root context
    }
    List<String> violations = new ArrayList<>();
    for (RequestMappingHandlerMapping mapping :
        event.getApplicationContext().getBeansOfType(RequestMappingHandlerMapping.class).values()) {
      violations.addAll(validate(mapping.getHandlerMethods(), permissionRegistry));
    }
    if (violations.isEmpty()) {
      return;
    }
    String message =
        "API handlers with invalid authorization markers (each handler under "
            + API_PREFIX
            + " needs exactly one of @RequiresPermission, @RequiresAnyPermission,"
            + " @AuthenticatedOnly or @PublicEndpoint, with known actions):\n  "
            + String.join("\n  ", violations);
    if (failOnError) {
      throw new IllegalStateException(message);
    }
    log.error("{}\nStartup continues because muxon.authz.validation.fail-on-error=false.", message);
  }

  /** Returns one line per violation, sorted, for every handler mapped under {@link #API_PREFIX}. */
  public static List<String> validate(
      Map<RequestMappingInfo, HandlerMethod> handlers, PermissionRegistry registry) {
    TreeSet<String> out = new TreeSet<>();
    handlers.forEach(
        (info, handler) -> {
          if (!isApiHandler(info)) {
            return;
          }
          String name = AuthorizationMarkers.describe(handler) + " " + info.getPatternValues();
          AuthorizationMarkers.Resolution r = AuthorizationMarkers.resolve(handler);
          if (r.markers().isEmpty()) {
            out.add(name + ": no authorization marker");
            return;
          }
          if (!r.isValid()) {
            out.add(name + ": more than one authorization marker " + kinds(r.markers()));
            return;
          }
          if (r.single().kind() == AuthorizationMarkers.Kind.PLUGIN_ROUTE
              && handler.getBeanType() != PluginApiController.class) {
            out.add(name + ": only the routes of plugins may have @PluginRoute");
          }
          for (String action : r.single().actions()) {
            if (!registry.isKnown(action)) {
              out.add(name + ": unknown permission action '" + action + "'");
            }
          }
        });
    return List.copyOf(out);
  }

  private static boolean isApiHandler(RequestMappingInfo info) {
    return info.getPatternValues().stream().anyMatch(p -> p.startsWith(API_PREFIX));
  }

  private static List<AuthorizationMarkers.Kind> kinds(
      Collection<AuthorizationMarkers.Marker> markers) {
    return markers.stream().map(AuthorizationMarkers.Marker::kind).toList();
  }
}
