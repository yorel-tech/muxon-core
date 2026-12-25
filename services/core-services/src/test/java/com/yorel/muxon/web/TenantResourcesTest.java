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
package com.yorel.muxon.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.web.TenantResources.Type;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class TenantResourcesTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID VPC = UUID.randomUUID();
  private static final UUID SUBNET = UUID.randomUUID();

  private final EntityManager entityManager = mock(EntityManager.class);

  @SuppressWarnings("unchecked")
  private final TypedQuery<Long> query = mock(TypedQuery.class);

  private final TenantResources resources = new TenantResources();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(resources, "entityManager", entityManager);
    when(entityManager.createQuery(anyString(), eq(Long.class))).thenReturn(query);
    when(query.setParameter(any(Integer.class), any())).thenReturn(query);
  }

  @Test
  void anObjectMustMatchItsTenantAndTheParentsInThePath() {
    when(query.getSingleResult()).thenReturn(1L);

    assertTrue(
        resources.exists(
            Type.SUBNET, Map.of("tenantId", TENANT, "vpcId", VPC, "subnetId", SUBNET)::get));

    assertEquals(
        "SELECT COUNT(r) FROM SubnetEntity r WHERE 1 = 1"
            + " AND r.id = ?1 AND r.vpc.tenant.id = ?2 AND r.vpc.id = ?3",
        jpql());
    verify(query).setParameter(1, SUBNET);
    verify(query).setParameter(2, TENANT);
    verify(query).setParameter(3, VPC);
  }

  @Test
  void theTenantIsCheckedWhenThePathNamesNoParent() {
    when(query.getSingleResult()).thenReturn(0L);

    assertFalse(resources.exists(Type.SUBNET, Map.of("tenantId", TENANT, "subnetId", SUBNET)::get));

    assertEquals(
        "SELECT COUNT(r) FROM SubnetEntity r WHERE 1 = 1"
            + " AND r.id = ?1 AND r.vpc.tenant.id = ?2",
        jpql());
  }

  private String jpql() {
    ArgumentCaptor<String> jpql = ArgumentCaptor.forClass(String.class);
    verify(entityManager).createQuery(jpql.capture(), eq(Long.class));
    return jpql.getValue();
  }
}
