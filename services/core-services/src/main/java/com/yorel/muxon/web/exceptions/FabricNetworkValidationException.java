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
package com.yorel.muxon.web.exceptions;

/**
 * Fabric network configuration validation failure. Mapped to HTTP 422 with the offending field so
 * operators get actionable errors (missing zone, bad VLAN pool, unsafe MTU) instead of a generic
 * 400/500.
 */
public class FabricNetworkValidationException extends IllegalArgumentException {

  private final String field;

  public FabricNetworkValidationException(String field, String reason) {
    super("Invalid fabric network configuration: " + reason);
    this.field = field;
  }

  public String getField() {
    return field;
  }
}
