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
import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/** A request signed in with an API token. It keeps no copy of the secret. */
public class ApiTokenAuthentication extends AbstractAuthenticationToken {

  private final transient UserPrincipal principal;

  public ApiTokenAuthentication(UserPrincipal principal) {
    super(List.of());
    this.principal = principal;
    setAuthenticated(true);
  }

  @Override
  public UserPrincipal getPrincipal() {
    return principal;
  }

  @Override
  public Object getCredentials() {
    return "";
  }

  @Override
  public String getName() {
    return principal.username();
  }
}
