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

import java.util.Objects;

/**
 * One permission action known to the platform, contributed by core, the enterprise edition or a
 * plugin.
 *
 * @param action stable action string, e.g. {@code vm:create}
 * @param description human-readable description
 * @param scope where the action applies
 */
public record PermissionDefinition(String action, String description, Permission.Scope scope) {

  public PermissionDefinition {
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(scope, "scope");
    if (action.isBlank()) {
      throw new IllegalArgumentException("Permission action must not be blank");
    }
    description = description == null ? "" : description;
  }

  public static PermissionDefinition of(Permission permission) {
    return new PermissionDefinition(
        permission.getAction(), permission.getDescription(), permission.getScope());
  }
}
