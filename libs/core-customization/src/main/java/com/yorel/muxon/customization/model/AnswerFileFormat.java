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

import com.fasterxml.jackson.annotation.JsonProperty;

/** Installers Muxon can hand an answer file to, and where each one looks for it. */
public enum AnswerFileFormat {
  @JsonProperty("proxmox")
  PROXMOX("proxmox-ais", "answer.toml"),
  @JsonProperty("kickstart")
  KICKSTART("OEMDRV", "ks.cfg");

  private final String volumeLabel;
  private final String fileName;

  AnswerFileFormat(String volumeLabel, String fileName) {
    this.volumeLabel = volumeLabel;
    this.fileName = fileName;
  }

  /** Filesystem label of the disk the installer searches for. */
  public String volumeLabel() {
    return volumeLabel;
  }

  public String fileName() {
    return fileName;
  }
}
