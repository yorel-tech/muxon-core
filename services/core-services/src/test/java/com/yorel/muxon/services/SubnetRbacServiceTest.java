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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.repository.SubnetRbacRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class SubnetRbacServiceTest {

  private final UUID subnet = UUID.randomUUID();
  private final UUID tenant = UUID.randomUUID();
  private final UUID stack = UUID.randomUUID();
  private final SubnetRbacRepository bindings = mock(SubnetRbacRepository.class);
  private final SubnetRbacService service = new SubnetRbacService();

  SubnetRbacServiceTest() {
    ReflectionTestUtils.setField(service, "rbacRepository", bindings);
  }

  @Test
  void aBindingOfTheTenantCoversItsStacks() {
    when(bindings.hasPermission(subnet, tenant, "ATTACH")).thenReturn(true);

    assertTrue(service.canAttach(subnet, tenant, stack));
    assertTrue(service.canAttach(subnet, tenant, null));
  }

  @Test
  void aBindingOfAStackCoversOnlyThatStack() {
    when(bindings.hasPermission(subnet, stack, "ATTACH")).thenReturn(true);

    assertTrue(service.canAttach(subnet, tenant, stack));
    assertFalse(service.canAttach(subnet, tenant, UUID.randomUUID()));
    assertFalse(service.canAttach(subnet, tenant, null));
  }
}
