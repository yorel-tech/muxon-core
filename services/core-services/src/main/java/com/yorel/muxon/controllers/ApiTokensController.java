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

import com.yorel.muxon.api.ApiTokensApi;
import com.yorel.muxon.api.model.ApiToken;
import com.yorel.muxon.api.model.ApiTokenCreate;
import com.yorel.muxon.api.model.ApiTokenCreated;
import com.yorel.muxon.api.model.ApiTokenList;
import com.yorel.muxon.auth.AuthenticatedOnly;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.RequiresPermission;
import com.yorel.muxon.db.model.ApiTokenEntity;
import com.yorel.muxon.services.ApiTokenService;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ApiTokensController implements ApiTokensApi {

  private final ApiTokenService tokens;

  public ApiTokensController(ApiTokenService tokens) {
    this.tokens = tokens;
  }

  @Override
  @AuthenticatedOnly
  public ResponseEntity<ApiTokenList> listMyApiTokens() {
    return ResponseEntity.ok(list(tokens.listOwn().stream().map(t -> map(t, null)).toList()));
  }

  @Override
  @AuthenticatedOnly
  public ResponseEntity<ApiTokenCreated> createMyApiToken(ApiTokenCreate request) {
    ApiTokenService.Created created =
        tokens.create(
            request.getName(),
            request.getExpiresAt() == null ? null : request.getExpiresAt().toInstant());
    ApiTokenCreated body = new ApiTokenCreated();
    body.setToken(created.secret());
    body.setApiToken(map(created.token(), null));
    return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(body);
  }

  @Override
  @AuthenticatedOnly
  public ResponseEntity<Void> revokeMyApiToken(UUID tokenId) {
    tokens.revokeOwn(tokenId);
    return ResponseEntity.noContent().build();
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_READ)
  public ResponseEntity<ApiTokenList> listApiTokens() {
    return ResponseEntity.ok(
        list(tokens.listAll().stream().map(o -> map(o.token(), o.owner())).toList()));
  }

  @Override
  @RequiresPermission(Permission.Actions.SYSTEM_USER_MANAGE)
  public ResponseEntity<Void> revokeApiToken(UUID tokenId) {
    tokens.revokeAny(tokenId);
    return ResponseEntity.noContent().build();
  }

  private static ApiTokenList list(List<ApiToken> items) {
    ApiTokenList result = new ApiTokenList();
    result.setItems(items);
    result.setTotal(items.size());
    return result;
  }

  private static ApiToken map(ApiTokenEntity token, String owner) {
    ApiToken api = new ApiToken();
    api.setId(token.getId());
    api.setName(token.getName());
    api.setTokenPrefix(token.getTokenPrefix());
    api.setCreatedAt(token.getCreatedAt().atOffset(ZoneOffset.UTC));
    api.setExpiresAt(token.getExpiresAt().atOffset(ZoneOffset.UTC));
    Instant lastUsed = token.getLastUsedAt();
    api.setLastUsedAt(lastUsed == null ? null : lastUsed.atOffset(ZoneOffset.UTC));
    api.setOwner(owner);
    return api;
  }
}
