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
 * Lets a role held in any tenant satisfy the permission of a handler whose path names no tenant.
 *
 * <p>Without this annotation such a handler only accepts roles that apply to the whole platform.
 * Add it only when the handler checks the owning tenant itself, or returns nothing that belongs to
 * a tenant. It is used next to {@link RequiresPermission} or {@link RequiresAnyPermission} and has
 * no effect on {@code /api/v1/tenants/{tenantId}/...} paths.
 */
@Documented
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface AllowsTenantRoles {}
