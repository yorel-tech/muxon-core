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

import com.yorel.muxon.db.model.NetworkOperationEntity;
import com.yorel.muxon.db.repository.NetworkOperationRepository;
import com.yorel.muxon.providers.network.NetworkTelemetry;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Operator view of network operation history. Error text is redacted again on read. */
@Service
public class NetworkOperationsService {

  @Autowired private NetworkOperationRepository repository;

  public List<OperationView> history() {
    return repository.findTop100ByOrderByUpdatedAtDesc().stream().map(this::view).toList();
  }

  public String reconciliationStatus() {
    boolean drifted =
        repository.findByStatusOrderByUpdatedAtDesc("DRIFT").stream().findAny().isPresent();
    return drifted ? "DRIFT" : "IDLE";
  }

  private OperationView view(NetworkOperationEntity entity) {
    return new OperationView(
        entity.getId(),
        entity.getResourceType(),
        entity.getResourceId(),
        entity.getOperation(),
        entity.getProviderTaskId(),
        entity.getAttempt(),
        entity.getStatus(),
        entity.getErrorCategory(),
        NetworkTelemetry.redact(entity.getErrorMessage()));
  }

  public record OperationView(
      UUID id,
      String resourceType,
      UUID resourceId,
      String operation,
      String providerTaskId,
      int attempt,
      String status,
      String errorCategory,
      String errorMessage) {}
}
