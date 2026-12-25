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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import com.yorel.muxon.security.ApiTokenSecrets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

class ApiTokenServiceTest {

  private final ApiTokenRepository tokens = mock(ApiTokenRepository.class);
  private final IdpUserRepository users = mock(IdpUserRepository.class);
  private final ApiTokenService service =
      new ApiTokenService(tokens, users, mock(AuditService.class));
  private final IdpUserEntity user = new IdpUserEntity();

  @BeforeEach
  void setUp() {
    user.setId(UUID.randomUUID());
    user.setExternalId("ext-1");
    when(users.findByExternalId("ext-1")).thenReturn(List.of(user));
    when(tokens.save(any())).thenAnswer(call -> call.getArgument(0));
    signIn(false);
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void onlyTheHashOfTheSecretIsStored() {
    ApiTokenService.Created created = service.create("ci", null);

    assertTrue(created.secret().startsWith("mxn_"));
    assertEquals(ApiTokenSecrets.hash(created.secret()), created.token().getTokenHash());
    assertTrue(created.secret().startsWith(created.token().getTokenPrefix()));
    assertNotEquals(created.secret(), service.create("ci", null).secret());
    Duration life = Duration.between(Instant.now(), created.token().getExpiresAt());
    assertTrue(life.toDays() >= 89 && life.toDays() <= 90);
  }

  @Test
  void expiryMustBeInTheFutureAndWithinAYear() {
    assertThrows(
        IllegalArgumentException.class, () -> service.create("ci", Instant.now().minusSeconds(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.create("ci", Instant.now().plus(Duration.ofDays(366))));
    assertThrows(IllegalArgumentException.class, () -> service.create("  ", null));
  }

  @Test
  void thereIsALimitOfTokensPerUser() {
    when(tokens.countByUserId(user.getId())).thenReturn(50L);

    assertThrows(IllegalArgumentException.class, () -> service.create("ci", null));
  }

  @Test
  void aTokenCannotManageTokens() {
    signIn(true);

    assertStatus(403, () -> service.create("ci", null));
    assertStatus(403, service::listOwn);
    assertStatus(403, () -> service.revokeOwn(UUID.randomUUID()));
    assertStatus(403, service::listAll);
    assertStatus(403, () -> service.revokeAny(UUID.randomUUID()));
    verify(tokens, never()).delete(any());
  }

  @Test
  void anotherUsersTokenIsNotFound() {
    ApiTokenEntity other = new ApiTokenEntity();
    other.setUserId(UUID.randomUUID());
    UUID id = UUID.randomUUID();
    when(tokens.findById(id)).thenReturn(Optional.of(other));

    assertStatus(404, () -> service.revokeOwn(id));
    verify(tokens, never()).delete(any());
  }

  private static void signIn(boolean apiToken) {
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(
                new UserPrincipal("ext-1", "ana", List.of(), apiToken), null));
  }

  private static void assertStatus(int status, Runnable call) {
    ResponseStatusException e = assertThrows(ResponseStatusException.class, call::run);
    assertEquals(status, e.getStatusCode().value());
  }
}
