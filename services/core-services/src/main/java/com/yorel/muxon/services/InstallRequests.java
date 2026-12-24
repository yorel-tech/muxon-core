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

import com.yorel.muxon.api.model.AnswerFile;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.customization.model.AnswerFileFormat;
import com.yorel.muxon.customization.model.InstallSpec;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.toml.TomlMapper;

/** Checks the install-from-ISO part of a VM create request and prepares what is stored. */
final class InstallRequests {

  private static final int MAX_ANSWER_BYTES = 256 * 1024;
  private static final TomlMapper TOML = new TomlMapper();

  private InstallRequests() {}

  /** Returns null when the VM is not installed from an ISO. */
  static InstallSpec from(VmCreateRequest request) {
    AnswerFile answer = request.getAnswerFile();
    if (request.getInstallIsoContentItemId() == null) {
      if (answer != null) {
        throw new IllegalArgumentException("answer_file requires install_iso_content_item_id");
      }
      return null;
    }
    if (request.getContentItemId() != null) {
      throw new IllegalArgumentException(
          "install_iso_content_item_id cannot be combined with content_item_id");
    }
    if (answer == null) {
      return new InstallSpec(request.getInstallIsoContentItemId(), null);
    }
    if (request.getCustomization() != null) {
      throw new IllegalArgumentException(
          "answer_file cannot be combined with customization; set users in the answer file");
    }
    AnswerFileFormat format = check(answer);
    return new InstallSpec(
        request.getInstallIsoContentItemId(),
        new InstallSpec.AnswerFile(format, EncryptionUtil.encrypt(answer.getContent())));
  }

  private static AnswerFileFormat check(AnswerFile answer) {
    String content = answer.getContent();
    if (answer.getFormat() == null || content == null || content.isBlank()) {
      throw new IllegalArgumentException("answer_file needs a format and content");
    }
    if (content.getBytes(StandardCharsets.UTF_8).length > MAX_ANSWER_BYTES) {
      throw new IllegalArgumentException("answer_file.content must be at most 256 KB");
    }
    AnswerFileFormat format = AnswerFileFormat.valueOf(answer.getFormat().name());
    if (format == AnswerFileFormat.PROXMOX) {
      try {
        TOML.readTree(content);
      } catch (JacksonException e) {
        // The parser's message quotes the file, which can hold a password.
        int line = e.getLocation() == null ? -1 : e.getLocation().getLineNr();
        throw new IllegalArgumentException(
            "answer_file.content is not valid TOML" + (line > 0 ? " (line " + line + ")" : ""));
      }
    }
    return format;
  }
}
