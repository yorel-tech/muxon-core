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
package com.yorel.muxon.providers.network;

import java.util.Collection;

/** Provider network diagnostics are visible to operators with system settings authority. */
public final class NetworkDiagnosticsAccess {

  public static final String OPERATOR_AUTHORITY = "SYSTEM_SETTINGS";

  private NetworkDiagnosticsAccess() {}

  public static boolean allowed(Collection<String> authorities) {
    return authorities != null && authorities.contains(OPERATOR_AUTHORITY);
  }
}
