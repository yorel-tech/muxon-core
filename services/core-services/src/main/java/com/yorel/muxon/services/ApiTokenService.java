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
package com.yorel.muxon.services;

import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.ApiTokenEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.repository.ApiTokenRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.security.ApiTokenSecrets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Creating, listing and revoking personal API tokens. */
@Service
public class ApiTokenService {

  static final Duration DEFAULT_LIFETIME = Duration.ofDays(90);
  static final Duration MAX_LIFETIME = Duration.ofDays(365);
  static final int MAX_TOKENS_PER_USER = 50;
  private static final int MAX_NAME_LENGTH = 100;

  /** A new token with its secret, which cannot be read again. */
  public record Created(ApiTokenEntity token, String secret) {}

  /** A token with the name of the user who owns it. */
  public record Owned(ApiTokenEntity token, String owner) {}

  private final ApiTokenRepository tokens;
  private final IdpUserRepository users;
  private final AuditService auditService;

  public ApiTokenService(
      ApiTokenRepository tokens, IdpUserRepository users, AuditService auditService) {
    this.tokens = tokens;
    this.users = users;
    this.auditService = auditService;
  }

  @Transactional
  public Created create(String name, Instant expiresAt) {
    IdpUserEntity user = signedInUser();
    String trimmed = name == null ? "" : name.trim();
    if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException("A token needs a name of at most 100 characters");
    }
    Instant now = Instant.now();
    Instant end = expiresAt != null ? expiresAt : now.plus(DEFAULT_LIFETIME);
    if (!end.isAfter(now) || end.isAfter(now.plus(MAX_LIFETIME))) {
      throw new IllegalArgumentException(
          "A token must expire in the future and at most 365 days from now");
    }
    if (tokens.countByUserId(user.getId()) >= MAX_TOKENS_PER_USER) {
      throw new IllegalArgumentException("Revoke a token first: the limit is 50 tokens a user");
    }

    String secret = ApiTokenSecrets.generate();
    ApiTokenEntity token = new ApiTokenEntity();
    token.setId(UUID.randomUUID());
    token.setUserId(user.getId());
    token.setName(trimmed);
    token.setTokenHash(ApiTokenSecrets.hash(secret));
    token.setTokenPrefix(ApiTokenSecrets.shownPrefix(secret));
    token.setExpiresAt(end);
    token.setCreatedAt(now);
    ApiTokenEntity saved = tokens.save(token);
    audit("api_token:create", user, saved);
    return new Created(saved, secret);
  }

  public List<ApiTokenEntity> listOwn() {
    return tokens.findByUserIdOrderByCreatedAtDesc(signedInUser().getId());
  }

  @Transactional
  public void revokeOwn(UUID tokenId) {
    IdpUserEntity user = signedInUser();
    ApiTokenEntity token =
        tokens
            .findById(tokenId)
            .filter(t -> t.getUserId().equals(user.getId()))
            .orElseThrow(ApiTokenService::notFound);
    tokens.delete(token);
    audit("api_token:revoke", user, token);
  }

  /** Every user's tokens, for administrators. */
  public List<Owned> listAll() {
    requireInteractiveSignIn();
    Map<UUID, String> names = new LinkedHashMap<>();
    return tokens.findAllByOrderByCreatedAtDesc().stream()
        .map(
            token ->
                new Owned(
                    token,
                    names.computeIfAbsent(
                        token.getUserId(),
                        id -> users.findById(id).map(IdpUserEntity::getUsername).orElse(""))))
        .toList();
  }

  /** Revokes any user's token, for administrators. */
  @Transactional
  public void revokeAny(UUID tokenId) {
    UserPrincipal caller = requireInteractiveSignIn();
    ApiTokenEntity token = tokens.findById(tokenId).orElseThrow(ApiTokenService::notFound);
    tokens.delete(token);
    audit(
        "api_token:revoke",
        users.findByExternalId(caller.id()).stream().findFirst().orElse(null),
        token);
  }

  /** A token must not be able to create or remove tokens, or a leaked one could renew itself. */
  private static UserPrincipal requireInteractiveSignIn() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !(auth.getPrincipal() instanceof UserPrincipal caller)) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
    }
    if (caller.apiToken()) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "API tokens cannot be managed with an API token");
    }
    return caller;
  }

  private IdpUserEntity signedInUser() {
    UserPrincipal caller = requireInteractiveSignIn();
    return users.findByExternalId(caller.id()).stream()
        .findFirst()
        .orElseThrow(
            () ->
                new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "You need a role before you can create API tokens"));
  }

  private static ResponseStatusException notFound() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "API token not found");
  }

  private void audit(String action, IdpUserEntity actor, ApiTokenEntity token) {
    auditService.logAction(
        action,
        actor,
        null,
        token.getId(),
        Map.of(
            "name", token.getName(),
            "ownerId", token.getUserId().toString(),
            "expiresAt", token.getExpiresAt().toString()));
  }
}
