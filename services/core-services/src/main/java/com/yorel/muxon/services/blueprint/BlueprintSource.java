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
package com.yorel.muxon.services.blueprint;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A blueprint that does not come from the tenant's own list, such as a published version of the
 * enterprise edition.
 *
 * @param id what approval rules see as the target
 * @param definition the YAML
 * @param templateIds the VM templates that names in the YAML and in its options stand for. Other
 *     names are looked up as usual.
 * @param request from which the deployment can be made again when it was held for approval
 * @param onSaved called in the transaction that saves the stack and its VMs
 */
public record BlueprintSource(
    UUID id, String definition, Map<String, UUID> templateIds, Object request, OnSaved onSaved) {

  /** Throwing undoes the deployment. */
  public interface OnSaved {
    void saved(UUID stackId, List<UUID> vmIds);
  }

  /** Leaves out the request, which can hold passwords. */
  @Override
  public String toString() {
    return "BlueprintSource[" + id + "]";
  }
}
