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

import java.util.Arrays;
import java.util.Collection;
import org.springframework.stereotype.Component;

/** Contributes every {@link Permission} enum value to the permission registry. */
@Component
public class CorePermissionContributor implements PermissionContributor {

  public static final String SOURCE = "core";

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Collection<PermissionDefinition> permissions() {
    return Arrays.stream(Permission.values()).map(PermissionDefinition::of).toList();
  }
}
