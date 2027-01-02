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

import com.google.protobuf.ByteString;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.PluginRoute;
import com.yorel.muxon.auth.Scope;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.TenantRepository;
import com.yorel.muxon.grpc.plugin.v1.ApiParameter;
import com.yorel.muxon.grpc.plugin.v1.ApiRequest;
import com.yorel.muxon.grpc.plugin.v1.ApiResponse;
import com.yorel.muxon.grpc.plugin.v1.ApiUser;
import com.yorel.muxon.grpc.plugin.v1.PluginApiServiceGrpc;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Context;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginManifest.DeclaredPermission;
import com.yorel.muxon.plugins.PluginUnavailableException;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.plugin.PluginLicense;
import com.yorel.muxon.services.plugin.PluginRoutes;
import com.yorel.muxon.services.plugin.PluginRoutes.Match;
import com.yorel.muxon.web.dto.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

/**
 * Passes requests to plugins. {@link com.yorel.muxon.auth.PermissionInterceptor} has checked the
 * route and its permission before.
 */
@RestController
public class PluginApiController {

  static final int MAX_REQUEST_BYTES = 1024 * 1024;
  static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024;
  private static final Duration TIME_LIMIT = Duration.ofSeconds(30);

  /** None of these is shown by a browser as a page of Muxon. All but JSON are downloads. */
  private static final List<MediaType> TYPES =
      List.of(
          MediaType.APPLICATION_JSON,
          MediaType.parseMediaType("text/csv"),
          MediaType.APPLICATION_PDF,
          MediaType.APPLICATION_OCTET_STREAM);

  private static final Logger log = LoggerFactory.getLogger(PluginApiController.class);

  private final PluginRoutes routes;
  private final PluginConnections connections;
  private final AuthorizationService authorization;
  private final ObjectProvider<PluginLicense> license;
  private final AuditService audit;
  private final IdpUserRepository users;
  private final TenantRepository tenants;

  public PluginApiController(
      PluginRoutes routes,
      PluginConnections connections,
      AuthorizationService authorization,
      ObjectProvider<PluginLicense> license,
      AuditService audit,
      IdpUserRepository users,
      TenantRepository tenants) {
    this.routes = routes;
    this.connections = connections;
    this.authorization = authorization;
    this.license = license;
    this.audit = audit;
    this.users = users;
    this.tenants = tenants;
  }

  @RequestMapping(PluginRoutes.SYSTEM)
  @PluginRoute
  public ResponseEntity<Object> system(
      HttpServletRequest request, @AuthenticationPrincipal UserPrincipal user) throws IOException {
    return pass(request, user);
  }

  @RequestMapping(PluginRoutes.TENANT)
  @PluginRoute
  public ResponseEntity<Object> tenant(
      HttpServletRequest request, @AuthenticationPrincipal UserPrincipal user) throws IOException {
    return pass(request, user);
  }

  private ResponseEntity<Object> pass(HttpServletRequest request, UserPrincipal user)
      throws IOException {
    Match match = routes.find(request).orElseThrow();
    boolean changes = !"GET".equals(request.getMethod());
    if (changes && match.plugin().needsEnterprise()) {
      license.ifAvailable(PluginLicense::requireWritable);
    }
    byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
    if (body.length > MAX_REQUEST_BYTES) {
      return error(HttpStatus.CONTENT_TOO_LARGE, "A request to a plugin can have at most 1 MB");
    }
    ResponseEntity<Object> response = ask(match, request, user, body);
    if (changes) {
      audit(match, user, response.getStatusCode().value());
    }
    return response;
  }

  private ResponseEntity<Object> ask(
      Match match, HttpServletRequest request, UserPrincipal user, byte[] body) {
    String operation = UUID.randomUUID().toString();
    String tenant = match.tenantId() == null ? "" : match.tenantId().toString();
    ApiRequest.Builder question =
        ApiRequest.newBuilder()
            .setMethod(match.route().method())
            .setRoute(match.route().path())
            .putAllPathValues(match.pathValues())
            .addAllQuery(query(request.getQueryString()))
            .setContentType(request.getContentType() == null ? "" : request.getContentType())
            .setBody(ByteString.copyFrom(body))
            .setTenantId(tenant)
            .setOperationId(operation)
            .setUser(
                ApiUser.newBuilder()
                    .setId(user.id())
                    .setName(user.username() == null ? "" : user.username())
                    .addAllPermissions(permissions(match, user)));
    ApiResponse answer;
    try {
      answer =
          connections.call(
              match.plugin().target(),
              Kind.API,
              TIME_LIMIT,
              new Context(tenant.isEmpty() ? null : tenant, operation),
              (channel, deadline) ->
                  PluginApiServiceGrpc.newBlockingStub(channel)
                      .withDeadline(deadline)
                      .handle(question.build()));
    } catch (PluginUnavailableException e) {
      log.warn("{} {}: {}", match.route(), match.plugin().name(), e.getMessage());
      String name = match.plugin().manifest().displayName();
      return e.answered()
          ? error(HttpStatus.BAD_GATEWAY, "The plugin " + name + " reported an error")
          : error(HttpStatus.SERVICE_UNAVAILABLE, "The plugin " + name + " does not answer");
    }
    return answer(match, answer);
  }

  /** From the address only. The servlet would also read a form from the body. */
  private static List<ApiParameter> query(String query) {
    return UriComponentsBuilder.newInstance()
        .query(query)
        .build()
        .getQueryParams()
        .entrySet()
        .stream()
        .map(
            p ->
                ApiParameter.newBuilder()
                    .setName(decode(p.getKey()))
                    .addAllValues(
                        p.getValue().stream().map(v -> v == null ? "" : decode(v)).toList())
                    .build())
        .toList();
  }

  private static String decode(String text) {
    return UriUtils.decode(text.replace('+', ' '), StandardCharsets.UTF_8);
  }

  private List<String> permissions(Match match, UserPrincipal user) {
    return match.plugin().manifest().permissions().stream()
        .filter(p -> p.tenantScope() == (match.tenantId() != null))
        .map(DeclaredPermission::action)
        .filter(
            action ->
                match.tenantId() != null
                    ? authorization.isAllowedForTenant(user, action, match.tenantId().toString())
                    : authorization.isAllowed(user, action, Scope.SYSTEM, null))
        .sorted()
        .toList();
  }

  private static ResponseEntity<Object> answer(Match match, ApiResponse answer) {
    int status = answer.getStatus();
    boolean passed = (status >= 200 && status < 300) || (status >= 400 && status < 500);
    MediaType type = answer.getBody().isEmpty() ? null : type(answer.getContentType());
    if (!passed
        || (type == null && !answer.getBody().isEmpty())
        || answer.getBody().size() > MAX_RESPONSE_BYTES) {
      log.warn(
          "{} {} answered with status {}, type '{}' and {} bytes, which is not allowed",
          match.route(),
          match.plugin().name(),
          status,
          answer.getContentType(),
          answer.getBody().size());
      return error(
          HttpStatus.BAD_GATEWAY,
          "The plugin " + match.plugin().manifest().displayName() + " gave a wrong answer");
    }
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Content-Type-Options", "nosniff");
    headers.setCacheControl("no-store");
    if (type == null) {
      return ResponseEntity.status(status).headers(headers).build();
    }
    headers.setContentType(type);
    if (!type.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)) {
      String name = StringUtils.getFilename(answer.getFileName());
      headers.setContentDisposition(
          ContentDisposition.attachment()
              .filename(name == null || name.isBlank() ? "download" : name, StandardCharsets.UTF_8)
              .build());
    }
    return ResponseEntity.status(status).headers(headers).body(answer.getBody().toByteArray());
  }

  private static MediaType type(String text) {
    try {
      MediaType type = MediaType.parseMediaType(text);
      return TYPES.stream().filter(type::equalsTypeAndSubtype).findFirst().orElse(null);
    } catch (InvalidMediaTypeException e) {
      return null;
    }
  }

  private static ResponseEntity<Object> error(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .body(new ErrorResponse(status.name(), message, System.currentTimeMillis()));
  }

  private void audit(Match match, UserPrincipal user, int status) {
    IdpUserEntity actor = users.findByExternalId(user.id()).stream().findFirst().orElse(null);
    TenantEntity tenant =
        match.tenantId() == null ? null : tenants.findById(match.tenantId()).orElse(null);
    audit.logAction(
        "plugin:request",
        actor,
        tenant,
        match.plugin().id(),
        Map.of(
            "plugin", match.plugin().name(),
            "route", match.route().toString(),
            "status", status));
  }
}
