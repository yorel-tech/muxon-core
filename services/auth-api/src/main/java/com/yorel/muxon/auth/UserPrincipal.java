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

import java.util.List;

/**
 * The caller of a request.
 *
 * @param id the identity provider's ID of the user
 * @param apiToken true when the request was signed in with an API token
 */
public record UserPrincipal(String id, String username, List<String> roles, boolean apiToken) {

  public UserPrincipal(String id, String username, List<String> roles) {
    this(id, username, roles, false);
  }
}
