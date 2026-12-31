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

import com.yorel.muxon.api.model.ComputeProfile;
import com.yorel.muxon.db.model.SecurityGroupEntity;
import com.yorel.muxon.db.model.SubnetEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.SecurityGroupRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.services.ComputeProfileService;
import com.yorel.muxon.services.content.ContentLibraryService;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Finds what a blueprint names: subnets, security groups, VM templates and compute profiles. Each
 * can be given by ID or by name. Whether the tenant may use an ID is checked when the VM is saved.
 */
@Component
class BlueprintReferences {

  private final SubnetRepository subnetRepository;
  private final SecurityGroupRepository securityGroupRepository;
  private final ContentItemRepository contentItemRepository;
  private final ComputeProfileService computeProfileService;

  BlueprintReferences(
      SubnetRepository subnetRepository,
      SecurityGroupRepository securityGroupRepository,
      ContentItemRepository contentItemRepository,
      ComputeProfileService computeProfileService) {
    this.subnetRepository = subnetRepository;
    this.securityGroupRepository = securityGroupRepository;
    this.contentItemRepository = contentItemRepository;
    this.computeProfileService = computeProfileService;
  }

  /** Finds a subnet of the grant by ID, name, or {@code vpc/subnet}. */
  SubnetEntity subnet(UUID grantId, String reference) {
    List<SubnetEntity> matches =
        subnetRepository
            .findInGrantByStatusNot(grantId, SubnetEntity.SubnetStatus.DELETING)
            .stream()
            .filter(
                subnet ->
                    reference.equals(subnet.getId().toString())
                        || reference.equals(subnet.getName())
                        || reference.equals(subnet.getVpc().getName() + "/" + subnet.getName()))
            .toList();
    return only(matches, "subnet", reference, "Write it as <vpc>/<subnet>.");
  }

  /** Finds a security group in the VPC of the subnet. */
  UUID securityGroup(SubnetEntity subnet, String reference) {
    List<SecurityGroupEntity> matches =
        securityGroupRepository.findByVpcId(subnet.getVpc().getId()).stream()
            .filter(
                group ->
                    reference.equals(group.getId().toString()) || reference.equals(group.getName()))
            .toList();
    return only(matches, "security group", reference, "Use its ID.").getId();
  }

  /** Finds a VM template in the tenant's own libraries and the platform's. */
  UUID template(UUID tenantId, String reference) {
    return byIdOrName(
        reference,
        name ->
            only(
                    contentItemRepository.findTemplatesByName(
                        List.of(tenantId, ContentLibraryService.SYSTEM_TENANT_ID), name),
                    "VM template",
                    name,
                    "Use its ID.")
                .getId());
  }

  /** A template whose ID is known. It can be deleted since then. */
  UUID fixedTemplate(UUID id, String name) {
    if (!contentItemRepository.existsById(id)) {
      throw unprocessable("The VM template " + name + " of this blueprint no longer exists");
    }
    return id;
  }

  UUID profile(UUID tenantId, UUID grantId, String reference) {
    return byIdOrName(
        reference,
        name -> {
          List<ComputeProfile> matches =
              computeProfileService.listUsableProfiles(tenantId, grantId).stream()
                  .filter(profile -> name.equals(profile.getName()))
                  .toList();
          return only(matches, "compute profile", name, "Use its ID.").getId();
        });
  }

  private static UUID byIdOrName(String reference, Function<String, UUID> byName) {
    try {
      return UUID.fromString(reference);
    } catch (IllegalArgumentException e) {
      return byName.apply(reference);
    }
  }

  private static <T> T only(List<T> matches, String kind, String reference, String hint) {
    if (matches.isEmpty()) {
      throw unprocessable("This datacenter has no " + kind + " named " + reference);
    }
    if (matches.size() > 1) {
      throw unprocessable("There is more than one " + kind + " named " + reference + ". " + hint);
    }
    return matches.get(0);
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
