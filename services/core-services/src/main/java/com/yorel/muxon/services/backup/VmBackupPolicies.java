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

/** Decides how VMs are backed up. The Enterprise edition has one; without it no VM is. */
public interface VmBackupPolicies {

  /**
   * Called in the transaction that saves a new VM.
   *
   * @param policyId the policy the request names, or null for the tenant's default
   */
  void created(UUID tenantId, UUID vmId, UUID policyId);

  /** What to show with the VMs. VMs without an entry have nothing to show. */
  Map<UUID, VmBackupSummary> summaries(Collection<UUID> vmIds);
}
