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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class PermissionActionsTest {

  @Test
  void everyEnumValueHasAMatchingConstantAndViceVersa() throws IllegalAccessException {
    Map<String, String> constants = new TreeMap<>();
    for (Field f : Permission.Actions.class.getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
        constants.put(f.getName(), (String) f.get(null));
      }
    }
    Map<String, String> enumActions =
        Arrays.stream(Permission.values())
            .collect(
                Collectors.toMap(Enum::name, Permission::getAction, (a, b) -> a, TreeMap::new));

    assertEquals(enumActions, constants);
  }

  @Test
  void actionStringsAreUnique() {
    assertEquals(
        Permission.values().length,
        Arrays.stream(Permission.values()).map(Permission::getAction).distinct().count());
  }

  @Test
  void newActionsHaveExpectedScopes() {
    assertEquals(Permission.Scope.TENANT, Permission.NETWORK_EDIT.getScope());
    assertEquals(Permission.Scope.TENANT, Permission.IPAM_MANAGE.getScope());
    assertEquals(Permission.Scope.SYSTEM, Permission.NETWORK_OPERATION_READ.getScope());
    assertEquals(Permission.Scope.SYSTEM, Permission.NETWORK_OPERATION_RECONCILE.getScope());
    assertEquals(Permission.Scope.SYSTEM, Permission.TASK_READ.getScope());
    assertEquals(Permission.Scope.SYSTEM, Permission.TASK_MANAGE.getScope());
    assertEquals("vm:create", Permission.Actions.VM_CREATE);
  }
}
