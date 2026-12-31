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
package com.yorel.muxon.services.backup;

import com.yorel.muxon.api.model.VmBackupSummary;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Asks the edition's {@link VmBackupPolicies}, if there is one. */
@Component
public class VmBackups {

  /** Backs up nothing. */
  public static final VmBackups NONE = new VmBackups(null);

  private final ObjectProvider<VmBackupPolicies> policies;

  public VmBackups(ObjectProvider<VmBackupPolicies> policies) {
    this.policies = policies;
  }

  /**
   * @throws ResponseStatusException with 422 if a policy is named and this edition has none
   */
  public void created(UUID tenantId, UUID vmId, UUID policyId) {
    VmBackupPolicies active = active();
    if (active != null) {
      active.created(tenantId, vmId, policyId);
    } else if (policyId != null) {
      throw new ResponseStatusException(
          HttpStatusCode.valueOf(422), "Backup policies need the Enterprise edition");
    }
  }

  public Map<UUID, VmBackupSummary> summaries(Collection<UUID> vmIds) {
    VmBackupPolicies active = active();
    return active == null || vmIds.isEmpty() ? Map.of() : active.summaries(vmIds);
  }

  private VmBackupPolicies active() {
    return policies == null ? null : policies.getIfAvailable();
  }
}
