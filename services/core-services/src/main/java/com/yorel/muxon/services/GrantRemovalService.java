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

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.StackEntity.StackStatus;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.repository.IpamPrefixDelegationRepository;
import com.yorel.muxon.db.repository.StackRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Removes tenants' access to datacenters.
 *
 * <p>A deleted VM or stack keeps its row, which refers to the grant. Those rows go with the grant.
 */
@Service
public class GrantRemovalService {

  private static final int MAX_NAMES = 5;

  private final TenantDatacenterGrantRepository grantRepository;
  private final VmRepository vmRepository;
  private final StackRepository stackRepository;
  private final IpamPrefixDelegationRepository delegationRepository;

  public GrantRemovalService(
      TenantDatacenterGrantRepository grantRepository,
      VmRepository vmRepository,
      StackRepository stackRepository,
      IpamPrefixDelegationRepository delegationRepository) {
    this.grantRepository = grantRepository;
    this.vmRepository = vmRepository;
    this.stackRepository = stackRepository;
    this.delegationRepository = delegationRepository;
  }

  /**
   * Removes a grant with the rows of its deleted VMs and stacks. Runs in the caller's transaction,
   * so that a refusal undoes everything the caller removed before it.
   *
   * @throws IllegalStateException if the grant has a VM or stack that is not deleted
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void remove(UUID grantId) {
    // Creating a VM takes the same lock, so no VM can be added after the check.
    TenantDatacenterGrantEntity grant = grantRepository.findByIdForUpdate(grantId).orElse(null);
    if (grant == null) {
      return;
    }
    refuseIfAny(
        grant, "VMs", vmRepository.findNamesByGrantIdAndStatusNot(grantId, VmStatus.DELETED));
    refuseIfAny(
        grant,
        "stacks",
        stackRepository.findNamesByGrantIdAndStatusNot(grantId, StackStatus.DELETING));

    delegationRepository.deleteAllByGrantId(grantId);
    vmRepository.deleteAllByGrantId(grantId);
    stackRepository.deleteAllByGrantId(grantId);
    grantRepository.delete(grant);
    grantRepository.flush();
  }

  private static void refuseIfAny(
      TenantDatacenterGrantEntity grant, String what, List<String> names) {
    if (names.isEmpty()) {
      return;
    }
    String listed = String.join(", ", names.subList(0, Math.min(names.size(), MAX_NAMES)));
    if (names.size() > MAX_NAMES) {
      listed += " and " + (names.size() - MAX_NAMES) + " more";
    }
    throw new IllegalStateException(
        String.format(
            "Tenant %s still has %s in datacenter %s: %s. Delete them first.",
            grant.getTenant().getName(), what, grant.getDatacenter().getName(), listed));
  }
}
