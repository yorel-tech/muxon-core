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

import java.util.regex.Pattern;

/**
 * Identity that a remote VPN gateway sends: an IPv4 address, a host name, or an e-mail address.
 *
 * <p>The value becomes part of the strongSwan configuration, so only harmless characters pass.
 */
public final class VpnPeerId {

  private static final Pattern VALID =
      Pattern.compile("(?:[A-Za-z0-9][A-Za-z0-9._-]*@)?[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?");

  private VpnPeerId() {}

  public static boolean isValid(String value) {
    return value != null && value.length() <= 255 && VALID.matcher(value).matches();
  }
}
