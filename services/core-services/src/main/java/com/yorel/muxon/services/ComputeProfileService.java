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

import com.yorel.muxon.api.model.ComputeProfile;
import com.yorel.muxon.api.model.ComputeProfileCreate;
import com.yorel.muxon.api.model.ComputeProfileList;
import com.yorel.muxon.api.model.ComputeProfileSpec;
import com.yorel.muxon.api.model.ComputeProfileUpdate;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.CpuSpec;
import com.yorel.muxon.api.model.DeviceRequest;
import com.yorel.muxon.api.model.Spec;
import com.yorel.muxon.auth.AuthorizationService;
import com.yorel.muxon.auth.Permission;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ComputeProfileEntity;
import com.yorel.muxon.db.repository.ComputeProfileRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.services.placement.VmPlacement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Service for compute profile (VM spec template) operations. */
@Service
public class ComputeProfileService {

  private static final int MAX_CPUS = 128; // ComputeSpec.cpus maximum

  @Autowired private ComputeProfileRepository computeProfileRepository;

  @Autowired private TenantDatacenterGrantRepository grantRepository;

  @Autowired private AuthorizationService authorizationService;

  @Autowired private ObjectMapper objectMapper;

  private VmPlacement placement = VmPlacement.NONE;

  @Autowired
  void setPlacement(VmPlacement placement) {
    this.placement = placement;
  }

  /** Create a new compute profile */
  @Transactional
  public ComputeProfile createProfile(ComputeProfileCreate request) {
    if (request.getTenantDatacenterGrantId() == null) {
      throw new IllegalArgumentException("tenantDatacenterGrantId is required");
    }
    requireGrantAccess(request.getTenantDatacenterGrantId(), Permission.COMPUTE_PROFILE_CREATE);
    requireUsableHardware(request.getSpec());
    ComputeProfileEntity entity = new ComputeProfileEntity();
    entity.setTenantDatacenterGrantId(request.getTenantDatacenterGrantId());
    entity.setName(request.getName());
    entity.setDescription(request.getDescription());
    entity.setSpec(specToJson(request.getSpec()));
    entity.setMetadata(request.getMetadata());
    entity.setTags(request.getTags());
    entity.setCreatedAt(Instant.now());
    entity.setUpdatedAt(Instant.now());

    entity = computeProfileRepository.save(entity);
    return toApiModel(entity);
  }

  /** Get a compute profile by ID */
  @Transactional(readOnly = true)
  public ComputeProfile getProfile(UUID profileId) {
    ComputeProfileEntity entity = requireReadable(profileId);
    return toApiModel(entity);
  }

  /**
   * Lists compute profiles with filters. Without a filter, lists the system profiles. Profiles of
   * tenants the caller cannot read are left out.
   */
  @Transactional(readOnly = true)
  public ComputeProfileList listProfiles(
      Integer page,
      Integer perPage,
      String sort,
      UUID tenantDatacenterGrantId,
      String name,
      List<String> tags) {
    Pageable all = Pageable.unpaged(Sort.by(sort != null ? sort : "name"));
    List<ComputeProfileEntity> matches;
    if (tenantDatacenterGrantId != null) {
      requireGrantAccess(tenantDatacenterGrantId, Permission.COMPUTE_PROFILE_READ);
      matches =
          computeProfileRepository
              .findByTenantDatacenterGrantId(tenantDatacenterGrantId, all)
              .getContent();
    } else if (name != null) {
      matches = readable(computeProfileRepository.findByNameContaining(name, all).getContent());
    } else if (tags != null && !tags.isEmpty()) {
      matches = readable(computeProfileRepository.findByTags(tags, all).getContent());
    } else {
      matches = computeProfileRepository.findSystemProfiles();
    }

    ComputeProfileList response = new ComputeProfileList();
    response.setItems(
        matches.stream().skip((page - 1L) * perPage).limit(perPage).map(this::toApiModel).toList());
    response.setTotal(matches.size());
    response.setPage(page);
    response.setPerPage(perPage);
    response.setTotalPages((int) Math.ceil((double) matches.size() / perPage));
    return response;
  }

  /**
   * Lists the profiles a tenant can create VMs from: the system profiles, plus those of one of its
   * datacenter grants when given. Smallest first.
   */
  @Transactional(readOnly = true)
  public List<ComputeProfile> listUsableProfiles(UUID tenantId, UUID grantId) {
    List<ComputeProfileEntity> profiles =
        new ArrayList<>(computeProfileRepository.findSystemProfiles());
    if (grantId != null) {
      grantRepository
          .findByIdAndTenant_Id(grantId, tenantId)
          .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
      profiles.addAll(
          computeProfileRepository
              .findByTenantDatacenterGrantId(grantId, Pageable.unpaged())
              .getContent());
    }
    return profiles.stream()
        .map(this::toApiModel)
        .sorted(
            Comparator.comparingInt((ComputeProfile p) -> orZero(cpusOf(p.getSpec())))
                .thenComparingInt(p -> orZero(memoryMbOf(p.getSpec())))
                .thenComparing(ComputeProfile::getName))
        .toList();
  }

  /**
   * Fills the values missing from a requested VM size with those of a compute profile.
   *
   * @param grantId grant the VM is created in; the profile must be a system profile or belong to it
   * @param requested size asked for, whose values win over the profile's; may be null
   */
  @Transactional(readOnly = true)
  public ComputeSpec applyProfile(UUID profileId, UUID grantId, ComputeSpec requested) {
    ComputeProfileSpec profile = usableSpec(profileId, grantId);

    ComputeSpec size = new ComputeSpec();
    size.setCpus(cpusOf(profile));
    size.setMemorySizeMb(memoryMbOf(profile));
    if (profile.getCpu() != null
        && profile.getCpu().getType() == CpuSpec.TypeEnum.HOST_PASSTHROUGH) {
      size.setNestedVirtualization(true);
    }
    size.setCpuType(profile.getCpuType());
    if (requested != null) {
      if (requested.getCpuType() != null) {
        size.setCpuType(requested.getCpuType());
      }
      if (requested.getCpus() != null) {
        size.setCpus(requested.getCpus());
      }
      if (requested.getMemorySizeMb() != null) {
        size.setMemorySizeMb(requested.getMemorySizeMb());
      }
      if (requested.getNestedVirtualization() != null) {
        size.setNestedVirtualization(requested.getNestedVirtualization());
      }
      size.setGuaranteedCpus(requested.getGuaranteedCpus());
      size.setGuaranteedMemoryMb(requested.getGuaranteedMemoryMb());
    }
    if (size.getCpus() != null && size.getCpus() > MAX_CPUS) {
      throw new IllegalArgumentException(
          "Compute profile has " + size.getCpus() + " CPUs; a VM can have at most " + MAX_CPUS);
    }
    return size;
  }

  /** The devices that VMs created from a profile ask for, or null. */
  @Transactional(readOnly = true)
  public List<DeviceRequest> devicesOf(UUID profileId, UUID grantId) {
    List<DeviceRequest> devices = usableSpec(profileId, grantId).getDevices();
    return devices == null || devices.isEmpty() ? null : devices;
  }

  private ComputeProfileSpec usableSpec(UUID profileId, UUID grantId) {
    return computeProfileRepository
        .findById(profileId)
        .filter(p -> p.isSystem() || grantId.equals(p.getTenantDatacenterGrantId()))
        .map(p -> jsonToSpec(p.getSpec()))
        .orElseThrow(() -> notFound(profileId));
  }

  /** Refuses what a VM could not be created with. */
  private void requireUsableHardware(Spec spec) {
    if (spec == null) {
      return;
    }
    boolean hasCpuType = spec.getCpuType() != null && !spec.getCpuType().isBlank();
    boolean hasDevices = spec.getDevices() != null && !spec.getDevices().isEmpty();
    if (hasCpuType || hasDevices) {
      placement.requireEdition();
    }
    if (hasCpuType
        && spec.getCpu() != null
        && spec.getCpu().getType() == CpuSpec.TypeEnum.HOST_PASSTHROUGH) {
      throw new IllegalArgumentException(
          "A profile with nested virtualization cannot have a CPU type");
    }
  }

  /** Update a compute profile */
  @Transactional
  public ComputeProfile updateProfile(UUID profileId, ComputeProfileUpdate request) {
    ComputeProfileEntity entity = requireWritable(profileId, Permission.COMPUTE_PROFILE_EDIT);

    if (request.getName() != null) {
      entity.setName(request.getName());
    }
    if (request.getDescription() != null) {
      entity.setDescription(request.getDescription());
    }
    if (request.getSpec() != null) {
      requireUsableHardware(request.getSpec());
      entity.setSpec(specToJson(request.getSpec()));
    }
    if (request.getMetadata() != null) {
      entity.setMetadata(request.getMetadata());
    }
    if (request.getTags() != null) {
      entity.setTags(request.getTags());
    }
    entity.setUpdatedAt(Instant.now());

    entity = computeProfileRepository.save(entity);
    return toApiModel(entity);
  }

  /** Delete a compute profile */
  @Transactional
  public void deleteProfile(UUID profileId) {
    computeProfileRepository.delete(requireWritable(profileId, Permission.COMPUTE_PROFILE_MANAGE));
  }

  /** Get metadata for a compute profile */
  @Transactional(readOnly = true)
  public java.util.Map<String, String> getMetadata(UUID profileId) {
    ComputeProfileEntity entity = requireReadable(profileId);
    return entity.getMetadata();
  }

  /** Update metadata for a compute profile */
  @Transactional
  public java.util.Map<String, String> updateMetadata(
      UUID profileId, java.util.Map<String, String> metadata) {
    ComputeProfileEntity entity = requireWritable(profileId, Permission.COMPUTE_PROFILE_EDIT);
    entity.setMetadata(metadata);
    entity.setUpdatedAt(Instant.now());
    entity = computeProfileRepository.save(entity);
    return entity.getMetadata();
  }

  private ComputeProfileEntity requireReadable(UUID profileId) {
    // Not found rather than forbidden, so that ids of other tenants' profiles are not confirmed.
    return computeProfileRepository
        .findById(profileId)
        .filter(p -> isAllowed(p, Permission.COMPUTE_PROFILE_READ))
        .orElseThrow(() -> notFound(profileId));
  }

  private ComputeProfileEntity requireWritable(UUID profileId, Permission permission) {
    ComputeProfileEntity profile = requireReadable(profileId);
    if (profile.isSystem()) {
      throw new IllegalStateException("System compute profiles cannot be changed");
    }
    requireGrantAccess(profile.getTenantDatacenterGrantId(), permission);
    return profile;
  }

  private List<ComputeProfileEntity> readable(List<ComputeProfileEntity> profiles) {
    return profiles.stream().filter(p -> isAllowed(p, Permission.COMPUTE_PROFILE_READ)).toList();
  }

  private boolean isAllowed(ComputeProfileEntity profile, Permission permission) {
    return profile.isSystem()
        ? permission == Permission.COMPUTE_PROFILE_READ
        : hasGrantAccess(profile.getTenantDatacenterGrantId(), permission);
  }

  private void requireGrantAccess(UUID grantId, Permission permission) {
    if (!hasGrantAccess(grantId, permission)) {
      throw new AccessDeniedException(permission.getAction() + " required");
    }
  }

  /**
   * Profile paths carry no tenant, so the endpoint check only proves the caller has the permission
   * in some tenant. This checks the tenant that owns the grant.
   */
  private boolean hasGrantAccess(UUID grantId, Permission permission) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
      return false;
    }
    return grantRepository
        .findById(grantId)
        .map(grant -> grant.getTenant().getId().toString())
        .filter(
            tenantId ->
                authorizationService.isAllowedForTenant(user, permission.getAction(), tenantId))
        .isPresent();
  }

  private static EntityNotFoundException notFound(UUID profileId) {
    return new EntityNotFoundException("Compute profile not found: " + profileId);
  }

  private static Integer cpusOf(ComputeProfileSpec spec) {
    if (spec == null || spec.getCpu() == null || spec.getCpu().getCores() == null) {
      return null;
    }
    return spec.getCpu().getCores()
        * orOne(spec.getCpu().getSockets())
        * orOne(spec.getCpu().getThreads());
  }

  private static Integer memoryMbOf(ComputeProfileSpec spec) {
    return spec == null || spec.getMemory() == null ? null : spec.getMemory().getSizeMb();
  }

  private static int orOne(Integer value) {
    return value != null ? value : 1;
  }

  private static int orZero(Integer value) {
    return value != null ? value : 0;
  }

  /** Convert entity to API model */
  private ComputeProfile toApiModel(ComputeProfileEntity entity) {
    ComputeProfile model = new ComputeProfile();
    model.setId(entity.getId());
    model.setName(entity.getName());
    model.setDescription(entity.getDescription());
    model.setTenantDatacenterGrantId(entity.getTenantDatacenterGrantId());
    model.setSpec(jsonToSpec(entity.getSpec()));
    model.setMetadata(entity.getMetadata());
    model.setTags(entity.getTags());
    model.setCreatedAt(instantToOffsetDateTime(entity.getCreatedAt()));
    model.setUpdatedAt(instantToOffsetDateTime(entity.getUpdatedAt()));
    model.setIsSystem(entity.isSystem());
    return model;
  }

  /** Convert Spec object to JSON string */
  private String specToJson(Spec spec) {
    try {
      return objectMapper.writeValueAsString(spec);
    } catch (Exception e) {
      throw new RuntimeException("Failed to convert spec to JSON", e);
    }
  }

  /** Convert JSON string to ComputeProfileSpec object */
  private ComputeProfileSpec jsonToSpec(String json) {
    if (json == null) {
      return null;
    }
    try {
      return objectMapper.readValue(json, ComputeProfileSpec.class);
    } catch (Exception e) {
      throw new RuntimeException("Failed to convert JSON to spec", e);
    }
  }

  /** Convert Instant to OffsetDateTime */
  private OffsetDateTime instantToOffsetDateTime(Instant instant) {
    if (instant == null) {
      return null;
    }
    return instant.atOffset(ZoneOffset.UTC);
  }

  public Map<String, String> getEntityMetadata(@NotNull UUID profileId) {
    return null;
  }

  public Map<String, String> updateEntityMetadata(
      @NotNull UUID profileId, @Valid Map<String, String> requestBody) {
    return null;
  }
}
