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
package com.yorel.muxon.customization.model;

import java.util.UUID;

/**
 * How a VM is installed from an ISO, stored as {@code vms.install}.
 *
 * @param isoItemId content library ISO the VM installs from; null once it has been detached
 * @param answerFile the user's answer file, or null when the installer is used by hand
 */
public record InstallSpec(UUID isoItemId, AnswerFile answerFile) {

  /** Device name by which the install ISO is detached. */
  public static final String DEVICE_NAME = "install";

  /**
   * @param format which installer reads the file
   * @param content the file, encrypted with the instance key
   */
  public record AnswerFile(AnswerFileFormat format, String content) {
    @Override
    public String toString() {
      return "AnswerFile[format=" + format + ", content=[REDACTED]]";
    }
  }
}
