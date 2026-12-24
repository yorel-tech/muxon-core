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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.yorel.muxon.auth.HandlerMappingScanner;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.web.TenantResources.Type;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

class TenantResourceInterceptorTest {

  private static final String TENANT = UUID.randomUUID().toString();
  private static final String VPC = UUID.randomUUID().toString();
  private static final String SUBNET = UUID.randomUUID().toString();

  /**
   * Path variables that are not looked up here. LoadBalancersService checks listeners and targets
   * against the load balancer in the path.
   */
  private static final Set<String> NOT_CHECKED_HERE =
      Set.of("tenantId", "datacenterId", "listenerId", "targetId");

  private final TenantResources resources = mock(TenantResources.class);
  private final TenantResourceInterceptor interceptor = new TenantResourceInterceptor(resources);

  @Test
  void pathsWithoutATenantOrAnObjectAreNotChecked() {
    assertTrue(preHandle(null));
    assertTrue(preHandle(Map.of("vpcId", VPC)));
    assertTrue(preHandle(Map.of("tenantId", TENANT, "vmId", VPC)));
    verifyNoInteractions(resources);
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyObjectInThePathIsLookedUp() {
    when(resources.exists(any(), any())).thenReturn(true);

    assertTrue(preHandle(Map.of("tenantId", TENANT, "vpcId", VPC, "subnetId", SUBNET)));

    verify(resources).exists(eq(Type.VPC), any());
    ArgumentCaptor<Function<String, UUID>> ids = ArgumentCaptor.forClass(Function.class);
    verify(resources).exists(eq(Type.SUBNET), ids.capture());
    assertEquals(TENANT, ids.getValue().apply("tenantId").toString());
    assertEquals(VPC, ids.getValue().apply("vpcId").toString());
    assertEquals(SUBNET, ids.getValue().apply("subnetId").toString());
    assertEquals(null, ids.getValue().apply("datacenterId"));
    verify(resources, never()).exists(eq(Type.STACK), any());
  }

  @Test
  void anObjectOutsideTheTenantIsNotFound() {
    when(resources.exists(eq(Type.VPC), any())).thenReturn(true);
    when(resources.exists(eq(Type.SUBNET), any())).thenReturn(false);

    EntityNotFoundException error =
        assertThrows(
            EntityNotFoundException.class,
            () -> preHandle(Map.of("tenantId", TENANT, "vpcId", VPC, "subnetId", SUBNET)));

    assertEquals("Subnet not found: " + SUBNET, error.getMessage());
  }

  @Test
  void aMalformedIdIsABadRequest() {
    when(resources.exists(any(), any()))
        .thenAnswer(call -> call.<Function<String, UUID>>getArgument(1).apply("vpcId") != null);

    assertThrows(
        IllegalArgumentException.class,
        () -> preHandle(Map.of("tenantId", TENANT, "vpcId", "not-an-id")));
  }

  /** A new networking or stack endpoint must name its objects with variables that are checked. */
  @Test
  void everyObjectInANetworkingOrStackPathIsChecked() {
    Set<String> checked =
        Arrays.stream(Type.values()).map(Type::variable).collect(Collectors.toSet());
    List<String> paths =
        HandlerMappingScanner.scan("com.yorel.muxon").keySet().stream()
            .flatMap(mapping -> mapping.getPatternValues().stream())
            .filter(path -> path.startsWith("/api/v1/tenants/{tenantId}/"))
            .filter(path -> path.matches(".*/(vpcs|stacks|floating-ips)(/.*)?"))
            .distinct()
            .toList();
    assertTrue(paths.size() > 20, "expected to discover the networking endpoints");

    Set<String> unchecked = new TreeSet<>();
    for (String path : paths) {
      Matcher variable = Pattern.compile("\\{(\\w+)}").matcher(path);
      while (variable.find()) {
        if (!checked.contains(variable.group(1)) && !NOT_CHECKED_HERE.contains(variable.group(1))) {
          unchecked.add(variable.group() + " in " + path);
        }
      }
    }
    assertEquals(Set.of(), unchecked, "Add these path variables to TenantResources.Type");
  }

  private boolean preHandle(Map<String, String> path) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    if (path != null) {
      request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, path);
    }
    return interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
  }
}
