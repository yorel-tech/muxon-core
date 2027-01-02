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
package com.yorel.muxon.api.enums;

public enum PluginCapabilityType {
  RUNTIME("runtime"),
  SERVICE("service"),
  RESOURCE_PROVIDER("resource-provider"),
  UI_EXTENSION("ui-extension"),
  API("api"),
  DIRECTORY_READER("directory-reader"),
  EMAIL_SENDER("email-sender"),
  USAGE_READER("usage-reader"),
  REQUEST_CHECK("request-check");

  private final String type;

  PluginCapabilityType(String type) {
    this.type = type;
  }

  /** The name in manifests. */
  public String type() {
    return type;
  }

  public static PluginCapabilityType ofType(String type) {
    for (PluginCapabilityType value : values()) {
      if (value.type.equals(type)) {
        return value;
      }
    }
    throw new IllegalArgumentException("Unknown capability type: " + type);
  }
}
