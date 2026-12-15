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

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Requires the caller to hold the given permission action (for example {@code "vm:create"}). Use
 * the constants in {@code Permission.Actions} for core actions.
 *
 * <p>Every handler under {@code /api/v1} must carry exactly one authorization marker: {@link
 * RequiresPermission}, {@link RequiresAnyPermission}, {@link AuthenticatedOnly} or {@link
 * PublicEndpoint}. A method-level marker replaces a class-level one. Handlers without a marker are
 * denied.
 */
@Documented
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequiresPermission {
  /** Permission action string, e.g. {@code Permission.Actions.VM_READ}. */
  String value();
}
