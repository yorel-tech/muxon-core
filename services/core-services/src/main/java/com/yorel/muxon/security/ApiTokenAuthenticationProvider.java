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
package com.yorel.muxon.security;

import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.ApiTokenEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.repository.ApiTokenRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.services.GroupMembershipSync;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.stereotype.Component;

/** Signs in a request that carries an API token as the user who owns the token. */
@Component
public class ApiTokenAuthenticationProvider {

  private static final Logger log = LoggerFactory.getLogger(ApiTokenAuthenticationProvider.class);

  /** How often the time of last use is written, so a busy script does not write on every call. */
  private static final Duration LAST_USED_PRECISION = Duration.ofMinutes(1);

  private final ApiTokenRepository tokens;
  private final IdpUserRepository users;
  private final UserRoleBindingViewRepository bindings;
  private final IdpAccountStatus accountStatus;

  private final GroupMembershipSync groupSync;

  public ApiTokenAuthenticationProvider(
      ApiTokenRepository tokens,
      IdpUserRepository users,
      UserRoleBindingViewRepository bindings,
      IdpAccountStatus accountStatus,
      GroupMembershipSync groupSync) {
    this.tokens = tokens;
    this.users = users;
    this.bindings = bindings;
    this.accountStatus = accountStatus;
    this.groupSync = groupSync;
  }

  public Authentication authenticate(Authentication authentication) throws AuthenticationException {
    String secret = ((BearerTokenAuthenticationToken) authentication).getToken();
    Instant now = Instant.now();
    ApiTokenEntity token =
        tokens
            .findByTokenHash(ApiTokenSecrets.hash(secret))
            .filter(t -> t.getExpiresAt().isAfter(now))
            .orElseThrow(() -> new InvalidBearerTokenException("Invalid or expired API token"));
    IdpUserEntity user =
        users
            .findById(token.getUserId())
            .orElseThrow(() -> new InvalidBearerTokenException("Invalid or expired API token"));
    requireActive(user);
    groupSync.refresh(user.getExternalId());

    if (token.getLastUsedAt() == null
        || token.getLastUsedAt().isBefore(now.minus(LAST_USED_PRECISION))) {
      tokens.touch(token.getId(), now);
    }

    List<String> roles =
        bindings.findByExternalId(user.getExternalId()).stream()
            .map(UserRoleBindingViewEntity::getRoleName)
            .distinct()
            .toList();
    String username = user.getUsername() != null ? user.getUsername() : user.getExternalId();
    return new ApiTokenAuthentication(
        new UserPrincipal(user.getExternalId(), username, roles, true));
  }

  private void requireActive(IdpUserEntity user) {
    boolean active;
    try {
      active = accountStatus.isActive(user);
    } catch (RuntimeException e) {
      log.warn("Refusing an API token: the identity provider could not be asked", e);
      throw new InvalidBearerTokenException("The token owner's account could not be checked");
    }
    if (!active) {
      throw new InvalidBearerTokenException("The token owner's account is disabled or deleted");
    }
  }
}
