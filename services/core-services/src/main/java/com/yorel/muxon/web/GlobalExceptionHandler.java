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

import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.placement.NoNodeFitsException;
import com.yorel.muxon.db.placement.Refusal;
import com.yorel.muxon.services.AuditService;
import com.yorel.muxon.services.InfrastructureAccess;
import com.yorel.muxon.services.actions.VmActionClosedException;
import com.yorel.muxon.web.dto.ErrorResponse;
import com.yorel.muxon.web.exceptions.ActionNotAllowedException;
import com.yorel.muxon.web.exceptions.CapacityException;
import com.yorel.muxon.web.exceptions.FabricNetworkValidationException;
import com.yorel.muxon.web.exceptions.PermissionDeniedException;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import com.yorel.muxon.web.exceptions.ResourceNotFoundException;
import com.yorel.muxon.web.exceptions.TooFewNodesForGroupsException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Global exception handler for REST controllers. Provides consistent error responses and audit
 * logging for all exceptions.
 */
@ControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger logger = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  private final AuditService auditService;
  private final InfrastructureAccess infrastructureAccess;

  public GlobalExceptionHandler(
      AuditService auditService, InfrastructureAccess infrastructureAccess) {
    this.auditService = auditService;
    this.infrastructureAccess = infrastructureAccess;
  }

  /** Handle permission denied exceptions. Returns HTTP 403 Forbidden. */
  @ExceptionHandler(PermissionDeniedException.class)
  public ResponseEntity<ErrorResponse> handlePermissionDenied(
      PermissionDeniedException ex, WebRequest request) {

    logError("Permission denied", ex, request);
    auditService.logAction("permission:denied", ex.getResourceId());

    ErrorResponse error =
        new ErrorResponse("PERMISSION_DENIED", ex.getMessage(), System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error);
  }

  /** An action that the blueprint of a VM does not allow. */
  @ExceptionHandler(VmActionClosedException.class)
  public ResponseEntity<ErrorResponse> handleVmActionClosed(
      VmActionClosedException ex, WebRequest request) {

    logError("VM action closed", ex, request);

    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(
            new ErrorResponse(
                "ACTION_NOT_ALLOWED_BY_BLUEPRINT", ex.getMessage(), System.currentTimeMillis()));
  }

  /** Handle resource not found exceptions. Returns HTTP 404 Not Found. */
  @ExceptionHandler(ResourceNotFoundException.class)
  public ResponseEntity<ErrorResponse> handleResourceNotFound(
      ResourceNotFoundException ex, WebRequest request) {

    logError("Resource not found", ex, request);
    auditService.logAction("resource:not_found", ex.getResourceId());

    ErrorResponse error =
        new ErrorResponse("RESOURCE_NOT_FOUND", ex.getMessage(), System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
  }

  /** Handle entity not found exceptions from services. Returns HTTP 404 Not Found. */
  @ExceptionHandler({
    EntityNotFoundException.class,
    jakarta.persistence.EntityNotFoundException.class
  })
  public ResponseEntity<ErrorResponse> handleEntityNotFound(
      RuntimeException ex, WebRequest request) {

    logError("Entity not found", ex, request);
    auditService.logAction("resource:not_found", null);

    ErrorResponse error =
        new ErrorResponse("RESOURCE_NOT_FOUND", ex.getMessage(), System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
  }

  /** Unmapped paths that fall through to the static resource handler (e.g. missing REST routes). */
  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<ErrorResponse> handleNoResourceFound(
      NoResourceFoundException ex, WebRequest request) {

    logError("No resource", ex, request);
    auditService.logAction("resource:not_found", null);

    ErrorResponse error =
        new ErrorResponse(
            "RESOURCE_NOT_FOUND",
            ex.getMessage() != null ? ex.getMessage() : "Not found",
            System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error);
  }

  /** Handle action not allowed exceptions. Returns HTTP 409 Conflict. */
  @ExceptionHandler(ActionNotAllowedException.class)
  public ResponseEntity<ErrorResponse> handleActionNotAllowed(
      ActionNotAllowedException ex, WebRequest request) {

    logError("Action not allowed", ex, request);
    auditService.logAction("action:not_allowed", ex.getResourceId());

    ErrorResponse error =
        new ErrorResponse("ACTION_NOT_ALLOWED", ex.getMessage(), System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
  }

  /**
   * Handle validation errors from @Valid annotations. Returns HTTP 400 Bad Request with field-level
   * error details.
   */
  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ErrorResponse> handleValidationErrors(
      MethodArgumentNotValidException ex, WebRequest request) {

    logError("Validation error", ex, request);

    // Extract field-level validation errors
    Map<String, String> validationErrors = new HashMap<>();
    ex.getBindingResult()
        .getAllErrors()
        .forEach(
            error -> {
              String fieldName = ((FieldError) error).getField();
              String errorMessage = error.getDefaultMessage();
              validationErrors.put(fieldName, errorMessage);
            });

    auditService.logAction("validation:failed", null, validationErrors);

    ErrorResponse error =
        new ErrorResponse(
            "VALIDATION_ERROR",
            "Request validation failed",
            System.currentTimeMillis(),
            validationErrors);

    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
  }

  /**
   * JSON body could not be deserialized (schema mismatch, unknown fields if enforced, malformed
   * JSON).
   */
  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ErrorResponse> handleHttpMessageNotReadable(
      HttpMessageNotReadableException ex, WebRequest request) {

    Throwable root = ex.getMostSpecificCause() != null ? ex.getMostSpecificCause() : ex;
    String rootMessage =
        root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    logger.warn(
        "Unreadable request body: {} - Request: {}", rootMessage, request.getDescription(false));
    logger.debug("Unreadable request body", ex);
    auditService.logAction(
        "validation:failed",
        null,
        Map.of("message", rootMessage, "type", root.getClass().getSimpleName()));

    ErrorResponse error =
        new ErrorResponse(
            "BAD_REQUEST",
            "Invalid or unreadable request body",
            System.currentTimeMillis(),
            Map.of("cause", rootMessage));

    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
  }

  /**
   * Fabric network configuration validation failures. Returns HTTP 422 Unprocessable Entity with
   * the offending field so operators can fix zone, VLAN pool, or MTU settings directly.
   */
  @ExceptionHandler(FabricNetworkValidationException.class)
  public ResponseEntity<ErrorResponse> handleFabricNetworkValidation(
      FabricNetworkValidationException ex, WebRequest request) {

    logError("Fabric network validation failed", ex, request);
    auditService.logAction(
        "validation:failed", null, Map.of("field", ex.getField(), "message", ex.getMessage()));

    ErrorResponse error =
        new ErrorResponse(
            "FABRIC_CONFIG_INVALID",
            ex.getMessage(),
            System.currentTimeMillis(),
            Map.of("field", ex.getField()));

    return ResponseEntity.unprocessableEntity().body(error);
  }

  /** Tenant limit exceeded. Returns HTTP 422 with one detail entry per exceeded limit. */
  @ExceptionHandler(QuotaExceededException.class)
  public ResponseEntity<ErrorResponse> handleQuotaExceeded(
      QuotaExceededException ex, WebRequest request) {

    logError("Quota exceeded", ex, request);
    auditService.logAction("quota:exceeded", null, ex.getViolations());

    ErrorResponse error =
        new ErrorResponse(
            "QUOTA_EXCEEDED", ex.getMessage(), System.currentTimeMillis(), ex.getViolations());

    return ResponseEntity.unprocessableEntity().body(error);
  }

  /** A guarantee that the datacenter or the tenant has no room for. */
  @ExceptionHandler(CapacityException.class)
  public ResponseEntity<ErrorResponse> handleCapacity(CapacityException ex, WebRequest request) {
    logError("Capacity exceeded", ex, request);
    return ResponseEntity.unprocessableEntity()
        .body(new ErrorResponse(ex.getCode(), ex.getMessage(), System.currentTimeMillis()));
  }

  /**
   * No server can take a VM. The details have the rules by their kind, and the reasons of each
   * server only for callers who may see the servers.
   */
  @ExceptionHandler(NoNodeFitsException.class)
  public ResponseEntity<ErrorResponse> handleNoNodeFits(
      NoNodeFitsException ex, WebRequest request) {

    logError("No server fits", ex, request);

    Refusal refusal = ex.refusal();
    Map<String, String> details = new LinkedHashMap<>();
    refusal
        .rules()
        .forEach(
            broken ->
                details.merge(
                    broken.key(), broken.shownName(), (one, other) -> one + ", " + other));
    if (infrastructureAccess.isAllowed()) {
      refusal
          .details()
          .forEach((node, reasons) -> details.put("server " + node, String.join(", ", reasons)));
    }
    return ResponseEntity.unprocessableEntity()
        .body(
            new ErrorResponse(
                NoNodeFitsException.CODE,
                refusal.textForTenant(),
                System.currentTimeMillis(),
                details));
  }

  /** The datacenter is too small for placement groups. */
  @ExceptionHandler(TooFewNodesForGroupsException.class)
  public ResponseEntity<ErrorResponse> handleTooFewNodesForGroups(
      TooFewNodesForGroupsException ex, WebRequest request) {

    logError("Too few servers for placement groups", ex, request);

    return ResponseEntity.unprocessableEntity()
        .body(
            new ErrorResponse(
                TooFewNodesForGroupsException.CODE, ex.getMessage(), System.currentTimeMillis()));
  }

  /** Handle illegal argument / business validation exceptions. Returns HTTP 400 Bad Request. */
  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorResponse> handleIllegalArgument(
      IllegalArgumentException ex, WebRequest request) {
    logError("Bad request", ex, request);
    logger.debug("Bad request detail", ex);
    auditService.logAction(
        "validation:failed",
        null,
        Map.of("message", ex.getMessage() != null ? ex.getMessage() : ""));

    ErrorResponse error =
        new ErrorResponse("BAD_REQUEST", ex.getMessage(), System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error);
  }

  /**
   * Business / lifecycle violations (e.g. VM not running, console resolve incomplete). Exposed to
   * clients so UIs are not stuck with a generic 500 body.
   */
  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ErrorResponse> handleIllegalState(
      IllegalStateException ex, WebRequest request) {

    logError("Illegal state", ex, request);
    auditService.logAction(
        "validation:failed",
        null,
        Map.of("message", ex.getMessage() != null ? ex.getMessage() : ""));

    String msg =
        ex.getMessage() != null
            ? ex.getMessage()
            : "Request cannot be completed in the current state";
    ErrorResponse error = new ErrorResponse("ILLEGAL_STATE", msg, System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.CONFLICT).body(error);
  }

  /** Handle all other uncaught exceptions. Returns HTTP 500 Internal Server Error. */
  /**
   * Honours the status of a {@link ResponseStatusException} (for example 422 for an unknown
   * permission action) instead of reporting it as an internal error.
   */
  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<ErrorResponse> handleResponseStatus(
      ResponseStatusException ex, WebRequest request) {
    HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
    String code = status != null ? status.name() : String.valueOf(ex.getStatusCode().value());
    if (ex.getStatusCode().is5xxServerError()) {
      logger.error("Request failed with status {}", code, ex);
    }
    ErrorResponse error = new ErrorResponse(code, ex.getReason(), System.currentTimeMillis());
    return ResponseEntity.status(ex.getStatusCode()).body(error);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> handleGenericException(Exception ex, WebRequest request) {

    logger.error("Unexpected error occurred", ex);
    auditService.logAction(
        "error:internal",
        null,
        Map.of(
            "exception",
            ex.getClass().getSimpleName(),
            "message",
            ex.getMessage() != null ? ex.getMessage() : "Unknown error"));

    ErrorResponse error =
        new ErrorResponse(
            "INTERNAL_ERROR", "An unexpected error occurred", System.currentTimeMillis());

    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
  }

  private void logError(String action, Exception ex, WebRequest request) {
    logger.error("{}: {} - Request: {}", action, ex.getMessage(), request.getDescription(false));
  }
}
