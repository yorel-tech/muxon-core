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
package com.yorel.muxon.worker.support;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.customization.model.GuestUser;
import com.yorel.muxon.customization.model.VmCustomizationSpec;
import com.yorel.muxon.customization.model.WindowsDomainJoin;

/** Decrypts the secrets of a stored customization spec, which only the worker needs in clear. */
public final class GuestSecrets {

  private GuestSecrets() {}

  public static void decrypt(VmCustomizationSpec spec) {
    if (spec.getLinux() != null && spec.getLinux().getUsers() != null) {
      for (GuestUser user : spec.getLinux().getUsers()) {
        user.setPassword(plain(user.getPassword()));
      }
    }
    if (spec.getWindows() != null) {
      spec.getWindows().setAdminPassword(plain(spec.getWindows().getAdminPassword()));
      WindowsDomainJoin join = spec.getWindows().getJoinDomain();
      if (join != null) {
        join.setPassword(plain(join.getPassword()));
      }
    }
  }

  /** Values written by earlier versions may still be in clear text. */
  private static String plain(String value) {
    return value != null && EncryptionUtil.isCurrentFormat(value)
        ? EncryptionUtil.decrypt(value)
        : value;
  }
}
