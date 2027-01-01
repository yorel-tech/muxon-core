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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;

import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.Refusal;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.InfrastructureAccess;
import com.yorel.muxon.web.dto.ErrorResponse;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

/** Verifies fabric config validation failures surface as actionable HTTP 422 responses. */
class GlobalExceptionHandlerTest {

  private final InfrastructureAccess infrastructure = mock(InfrastructureAccess.class);

  private GlobalExceptionHandler handler() {
    AuditService audit = mock(AuditService.class);
    Mockito.doNothing().when(audit).logAction(anyString(), any(), any());
    return new GlobalExceptionHandler(audit, infrastructure);
  }

  @Test
  void bothKindsOfEntityNotFoundMapTo404() {
    ExceptionHandlerMethodResolver resolver =
        new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);
    RuntimeException failure = new jakarta.persistence.EntityNotFoundException("Subnet not found");

    assertEquals("handleEntityNotFound", resolver.resolveMethod(failure).getName());
    assertEquals(
        "handleEntityNotFound",
        resolver
            .resolveMethodByExceptionType(com.yorel.muxon.common.EntityNotFoundException.class)
            .getName());
    ResponseEntity<ErrorResponse> response =
        handler().handleEntityNotFound(failure, mock(WebRequest.class));
    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    assertEquals("Subnet not found", response.getBody().getMessage());
  }

  @Test
  void fabricValidationMapsTo422WithFieldDetail() {
    FabricNetworkValidationException failure =
        new FabricNetworkValidationException("vlanPool", "vlanPool must satisfy 2 <= start");
    ResponseEntity<ErrorResponse> response =
        handler().handleFabricNetworkValidation(failure, mock(WebRequest.class));

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
    assertEquals("FABRIC_CONFIG_INVALID", response.getBody().getCode());
    assertEquals("vlanPool", response.getBody().getDetails().get("field"));
  }

  @Test
  void fabricValidationExceptionIsAnIllegalArgument() {
    // Ensures the 422 handler (most specific) wins over the generic 400 handler.
    FabricNetworkValidationException failure =
        new FabricNetworkValidationException("mtu", "unsafe for VXLAN");
    ResponseEntity<ErrorResponse> specific =
        handler().handleFabricNetworkValidation(failure, mock(WebRequest.class));
    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, specific.getStatusCode());
  }

  @Test
  void responseStatusExceptionKeepsItsStatusAndReason() {
    ResponseEntity<ErrorResponse> response =
        handler()
            .handleResponseStatus(
                new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Unknown permission action 'vm:teleport'"),
                mock(WebRequest.class));
    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
    assertEquals("Unknown permission action 'vm:teleport'", response.getBody().getMessage());
  }

  @Test
  void quotaExceededMapsTo422WithOneDetailPerLimit() {
    QuotaExceededException failure =
        new QuotaExceededException(Map.of("maxCpus", "vCPUs: 4 requested, 14 of 16 in use"));
    ResponseEntity<ErrorResponse> response =
        handler().handleQuotaExceeded(failure, mock(WebRequest.class));

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
    assertEquals("QUOTA_EXCEEDED", response.getBody().getCode());
    assertEquals(
        "Tenant limit exceeded: vCPUs: 4 requested, 14 of 16 in use",
        response.getBody().getMessage());
    assertEquals(
        "vCPUs: 4 requested, 14 of 16 in use", response.getBody().getDetails().get("maxCpus"));
  }

  @Test
  void tooFewServersForGroupsHasItsOwnCode() {
    ResponseEntity<ErrorResponse> response =
        handler()
            .handleTooFewNodesForGroups(
                new TooFewNodesForGroupsException(), mock(WebRequest.class));

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode());
    assertEquals("PLACEMENT_GROUP_NEEDS_THREE_NODES", response.getBody().getCode());
    assertEquals(
        "Placement groups need a datacenter with at least three servers",
        response.getBody().getMessage());
  }

  @Test
  void onlySystemAdministratorsReadWhyEachServerIsOut() {
    NoNodeFitsException failure =
        new NoNodeFitsException(
            new Refusal(
                "web",
                Map.of(
                    "pve1", java.util.List.of(new Refusal.Broken(Refusal.Rule.CPU_TYPE, "v3")))));

    ResponseEntity<ErrorResponse> forTenant =
        handler().handleNoNodeFits(failure, mock(WebRequest.class));
    assertEquals(422, forTenant.getStatusCode().value());
    assertEquals("PLACEMENT_IMPOSSIBLE", forTenant.getBody().getCode());
    assertEquals(Map.of("cpuType", "v3"), forTenant.getBody().getDetails());
    org.junit.jupiter.api.Assertions.assertFalse(forTenant.getBody().getMessage().contains("pve1"));

    Mockito.when(infrastructure.isAllowed()).thenReturn(true);
    assertEquals(
        Map.of("cpuType", "v3", "server pve1", "does not fit CPU type v3"),
        handler().handleNoNodeFits(failure, mock(WebRequest.class)).getBody().getDetails());
  }
}
