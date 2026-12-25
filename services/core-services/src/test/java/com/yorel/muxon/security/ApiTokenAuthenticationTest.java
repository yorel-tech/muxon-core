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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.ApiTokenEntity;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.repository.ApiTokenRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.services.GroupMembershipSync;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

class ApiTokenAuthenticationTest {

  private final ApiTokenRepository tokens = mock(ApiTokenRepository.class);
  private final IdpUserRepository users = mock(IdpUserRepository.class);
  private final IdpAccountStatus status = mock(IdpAccountStatus.class);
  private final GroupMembershipSync groupSync = mock(GroupMembershipSync.class);
  private final ApiTokenAuthenticationProvider provider =
      new ApiTokenAuthenticationProvider(
          tokens, users, mock(UserRoleBindingViewRepository.class), status, groupSync);

  private final String secret = ApiTokenSecrets.generate();
  private final ApiTokenEntity token = new ApiTokenEntity();
  private final IdpUserEntity user = new IdpUserEntity();

  @BeforeEach
  void setUp() {
    user.setId(UUID.randomUUID());
    user.setExternalId("ext-1");
    token.setId(UUID.randomUUID());
    token.setUserId(user.getId());
    token.setExpiresAt(Instant.now().plusSeconds(60));
    when(tokens.findByTokenHash(ApiTokenSecrets.hash(secret))).thenReturn(Optional.of(token));
    when(users.findById(user.getId())).thenReturn(Optional.of(user));
    when(status.isActive(user)).thenReturn(true);
  }

  @Test
  void signsInTheOwnerAndRecordsTheUse() {
    UserPrincipal principal = (UserPrincipal) authenticate(secret);

    assertEquals("ext-1", principal.id());
    assertTrue(principal.apiToken());
    verify(groupSync).refresh("ext-1");
    verify(tokens).touch(any(), any());
  }

  @Test
  void recentUseIsNotWrittenAgain() {
    token.setLastUsedAt(Instant.now());

    authenticate(secret);

    verify(tokens, never()).touch(any(), any());
  }

  @Test
  void unknownAndExpiredTokensAreRefused() {
    assertRefused(ApiTokenSecrets.generate());

    token.setExpiresAt(Instant.now().minusSeconds(1));
    assertRefused(secret);
  }

  @Test
  void aDisabledOwnerIsRefused() {
    when(status.isActive(user)).thenReturn(false);

    assertRefused(secret);
  }

  @Test
  void anUnreachableIdentityProviderRefusesTheToken() {
    when(status.isActive(user)).thenThrow(new RuntimeException("connection refused"));

    assertRefused(secret);
  }

  @Test
  void onlyBearerHeadersWithThePrefixAreApiTokens() {
    assertTrue(SecurityConfig.isApiToken(request("Bearer " + secret)));
    assertTrue(SecurityConfig.isApiToken(request("bearer " + secret)));
    assertFalse(SecurityConfig.isApiToken(request("Bearer eyJhbGciOi.x.y")));
    assertFalse(SecurityConfig.isApiToken(request("Basic mxn_abc")));
    assertFalse(SecurityConfig.isApiToken(new MockHttpServletRequest()));
  }

  private static MockHttpServletRequest request(String authorization) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", authorization);
    return request;
  }

  private Object authenticate(String value) {
    return provider.authenticate(new BearerTokenAuthenticationToken(value)).getPrincipal();
  }

  private void assertRefused(String value) {
    assertThrows(InvalidBearerTokenException.class, () -> authenticate(value));
  }
}
