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
package com.yorel.muxon.services.approval;

import com.yorel.muxon.api.model.VmSpec;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A change that approval rules can hold.
 *
 * @param grantId the tenant's access to the datacenter; null for a lease
 * @param targetId the existing VM or stack that changes, or the blueprint that is deployed; null
 *     for a new VM
 * @param targetName the name of the VM or stack, also of one that does not exist yet
 * @param vms the VMs that are created or change size; empty for a lease
 * @param lease the new expiry date; null for every other kind
 * @param request the body of the API request, from which the change can be made again. It can hold
 *     passwords.
 * @param note what the user wrote for whoever approves it, or null
 */
public record GovernedChange(
    Kind kind,
    UUID tenantId,
    UUID grantId,
    UUID targetId,
    String targetName,
    List<VmChange> vms,
    Renewal lease,
    Object request,
    String note) {

  public enum Kind {
    VM_CREATE,
    BLUEPRINT_DEPLOY,
    VM_RESIZE,
    VM_DISK_ADD,
    VM_LEASE_RENEW,
    STACK_LEASE_RENEW,
    VM_RESTORE
  }

  /**
   * @param before null for a new VM
   * @param templateId the template of a new VM, or null
   */
  public record VmChange(String name, VmSpec before, VmSpec after, UUID templateId) {}

  /**
   * An expiry date that moves later.
   *
   * @param renewals how often it was moved later before
   */
  public record Renewal(Instant from, Instant to, int renewals) {}

  /** Leaves out the request, so that no password ends up in a log. */
  @Override
  public String toString() {
    return "GovernedChange[" + kind + " " + targetName + " in tenant " + tenantId + "]";
  }
}
