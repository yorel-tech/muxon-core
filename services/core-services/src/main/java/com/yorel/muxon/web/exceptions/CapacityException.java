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

/** Something was promised that is not there. Mapped to HTTP 422. */
public class CapacityException extends RuntimeException {

  /** The guarantees of all tenants would exceed the servers of the datacenter. */
  public static final String CAPACITY_EXCEEDED = "CAPACITY_EXCEEDED";

  /** The guarantees of a tenant's VMs would exceed what is guaranteed to the tenant. */
  public static final String GUARANTEE_EXCEEDED = "GUARANTEE_EXCEEDED";

  private final String code;

  public CapacityException(String code, String message) {
    super(message);
    this.code = code;
  }

  public String getCode() {
    return code;
  }
}
