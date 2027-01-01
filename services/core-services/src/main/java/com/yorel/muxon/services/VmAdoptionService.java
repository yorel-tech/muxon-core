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

import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.enums.VmPowerState;
import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.api.model.AdoptedVm;
import com.yorel.muxon.api.model.ComputeSpec;
import com.yorel.muxon.api.model.DiskSpec;
import com.yorel.muxon.api.model.NetworkSpec;
import com.yorel.muxon.api.model.NicSpec;
import com.yorel.muxon.api.model.OsSpec;
import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.api.model.StorageSpec;
import com.yorel.muxon.api.model.UnmanagedVm;
import com.yorel.muxon.api.model.VmAdoptRequest;
import com.yorel.muxon.api.model.VmSpec;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.IdpUserEntity;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.IdpUserRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory;
import com.yorel.muxon.providers.proxmox.ProxmoxVmInventory.VmDetails;
import com.yorel.muxon.providers.proxmox.ProxmoxVmProvider;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Puts VMs that already exist on a Proxmox cluster under Muxon, and releases them again.
 *
 * <p>Both only change Muxon's database. The VM is read from Proxmox but never changed there, so it
 * keeps running.
 */
@Service
@RequiredArgsConstructor
public class VmAdoptionService {

  private static final int MAX_NAME_LENGTH = 63;

  private final DatacenterRepository datacenterRepository;
  private final ProviderRepository providerRepository;
  private final NodeRepository nodeRepository;
  private final TenantDatacenterGrantRepository grantRepository;
  private final VmRepository vmRepository;
  private final JobRepository jobRepository;
  private final IdpUserRepository idpUserRepository;
  private final TenantQuotaService tenantQuotaService;
  private final VmsService vmsService;
  private final AuditService auditService;
  private final PlatformTransactionManager transactionManager;
  private final ObjectMapper objectMapper;

  /** The VMs on the datacenter's cluster that Muxon does not manage. */
  public List<UnmanagedVm> listUnmanaged(UUID datacenterId) {
    ProviderEntity provider = requireProxmoxProvider(datacenterId);
    // Read Proxmox first: a VM that Muxon finishes creating meanwhile is then known here.
    List<ProxmoxVmInventory.ListedVm> found = fromProxmox(provider, ProxmoxVmInventory::list);
    Set<String> beingCreated = namesBeingCreated(provider.getId());
    Set<String> managed = vmRepository.findManagedExternalIds(provider.getId());
    return found.stream()
        .filter(vm -> !managed.contains(String.valueOf(vm.vmid())))
        .map(
            vm ->
                new UnmanagedVm()
                    .externalId(String.valueOf(vm.vmid()))
                    .name(vm.name())
                    .nodeName(vm.node())
                    .powerState(vm.powerState())
                    .cpus(vm.cpus())
                    .memoryMb(vm.memoryMb())
                    .blockedReason(blockedReason(vm.name(), vm.lock(), beingCreated)))
        .toList();
  }

  /** The adopted VMs of every tenant in the datacenter. */
  @Transactional(readOnly = true)
  public List<AdoptedVm> listAdopted(UUID datacenterId) {
    if (!datacenterRepository.existsById(datacenterId)) {
      throw new EntityNotFoundException("Datacenter not found: " + datacenterId);
    }
    Map<UUID, TenantDatacenterGrantEntity> grants =
        grantRepository.findByDatacenter_Id(datacenterId).stream()
            .collect(Collectors.toMap(TenantDatacenterGrantEntity::getId, Function.identity()));
    return vmRepository
        .findAdoptedByDatacenterIdAndStatusNot(datacenterId, VmStatus.DELETED)
        .stream()
        .map(vm -> toApi(vm, grants.get(vm.getTenantDatacenterGrantId())))
        .toList();
  }

  /** Gives a tenant a VM that already exists on the datacenter's cluster. */
  public AdoptedVm adopt(UUID datacenterId, VmAdoptRequest request) {
    ProviderEntity provider = requireProxmoxProvider(datacenterId);
    int vmid = Integer.parseInt(request.getExternalId());
    VmDetails found = fromProxmox(provider, inventory -> inventory.read(vmid));
    if (found.template()) {
      throw new IllegalStateException(
          "VM " + vmid + " is a template. Templates cannot be adopted.");
    }
    return new TransactionTemplate(transactionManager)
        .execute(status -> save(datacenterId, provider.getId(), request, found));
  }

  private AdoptedVm save(
      UUID datacenterId, UUID providerId, VmAdoptRequest request, VmDetails found) {
    // Two administrators could adopt the same VM at once, for two tenants.
    providerRepository
        .findByIdForUpdate(providerId)
        .orElseThrow(() -> new EntityNotFoundException("Provider not found: " + providerId));
    TenantDatacenterGrantEntity grant =
        grantRepository
            .findById(request.getTenantDatacenterGrantId())
            .orElseThrow(() -> new EntityNotFoundException("Tenant datacenter grant not found"));
    if (!datacenterId.equals(grant.getDatacenter().getId())) {
      throw unprocessable("The tenant's access is for another datacenter");
    }
    if (Boolean.FALSE.equals(grant.getAccess())) {
      throw unprocessable("The tenant's access to this datacenter is turned off");
    }

    String externalId = String.valueOf(found.vmid());
    // In this order, a VM that Muxon finishes creating between the two queries is in one of them.
    Set<String> beingCreated = namesBeingCreated(providerId);
    if (vmRepository.findManagedExternalIds(providerId).contains(externalId)) {
      throw new IllegalStateException("Muxon already manages VM " + externalId);
    }
    String blocked = blockedReason(found.name(), found.lock(), beingCreated);
    if (blocked != null) {
      throw new IllegalStateException(blocked);
    }
    String name = nameFor(request, found);
    if (!vmRepository.findNamesInUse(grant.getId(), List.of(name)).isEmpty()) {
      throw new IllegalStateException(
          "The tenant already has a VM named "
              + name
              + " in this datacenter. Choose another name.");
    }

    VmSpec spec = specOf(found, request.getStorageClass());
    vmsService.requireAllowedStorageClasses(grant.getTenant().getId(), grant, spec);
    tenantQuotaService.fitGuarantee(grant.getId(), spec);
    tenantQuotaService.checkVmFits(grant.getId(), spec);

    VmEntity vm = new VmEntity();
    vm.setTenantDatacenterGrantId(grant.getId());
    vm.setName(name);
    vm.setSpec(objectMapper.writeValueAsString(spec));
    vm.setStatus(VmStatus.valueOf(found.status().name()));
    vm.setPowerState(VmPowerState.valueOf(found.powerState().name()));
    vm.setNodeId(nodeId(providerId, found.node()));
    vm.setExternalId(externalId);
    vm.setIpAddresses(found.ipAddresses());
    vm.setHostname(found.hostname());
    vm.setAdoptedAt(Instant.now());
    VmEntity saved = vmRepository.save(vm);
    audit("vm:adopt", saved, grant);
    return toApi(saved, grant);
  }

  /** Removes an adopted VM from Muxon and leaves it as it is on Proxmox. */
  @Transactional
  public void release(UUID datacenterId, UUID vmId) {
    VmEntity vm =
        vmRepository
            .findById(vmId)
            .filter(v -> v.getAdoptedAt() != null && v.getStatus() != VmStatus.DELETED)
            .orElseThrow(() -> new EntityNotFoundException("Adopted VM not found"));
    TenantDatacenterGrantEntity grant =
        grantRepository
            .findById(vm.getTenantDatacenterGrantId())
            .filter(g -> datacenterId.equals(g.getDatacenter().getId()))
            .orElseThrow(() -> new EntityNotFoundException("Adopted VM not found"));
    if (!jobRepository
        .findByTargetEntityIdInAndStatusInOrderByCreatedAtAsc(
            List.of(vmId), Set.of(JobStatus.PENDING, JobStatus.RUNNING))
        .isEmpty()) {
      throw new IllegalStateException(
          "A task on " + vm.getName() + " is waiting or running. Release the VM once it is done.");
    }
    audit("vm:release", vm, grant);
    vmRepository.delete(vm);
  }

  /** Overridden in tests. */
  ProxmoxVmInventory connect(ProviderEntity provider) {
    return ProxmoxVmInventory.connect(provider.getEndpoint(), provider.getConnectionCredentials());
  }

  private <T> T fromProxmox(ProviderEntity provider, Function<ProxmoxVmInventory, T> read) {
    try {
      return read.apply(connect(provider));
    } catch (ProxmoxApiException e) {
      if (e.kind() == ProxmoxApiException.Kind.NOT_FOUND) {
        throw new EntityNotFoundException(e.getMessage());
      }
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
    }
  }

  private ProviderEntity requireProxmoxProvider(UUID datacenterId) {
    ProviderEntity provider =
        datacenterRepository
            .findByIdWithNodeClusterAndProvider(datacenterId)
            .orElseThrow(() -> new EntityNotFoundException("Datacenter not found: " + datacenterId))
            .getNodeCluster()
            .getProvider();
    if (provider.getType() != ProviderType.PROXMOX) {
      throw new IllegalArgumentException(
          "VMs can be adopted from Proxmox only. This datacenter uses " + provider.getType() + ".");
    }
    return provider;
  }

  /**
   * While Muxon creates a VM, the VM is already on Proxmox but its row has no Proxmox ID yet. Its
   * name is then all that tells it from a VM someone else made.
   */
  private Set<String> namesBeingCreated(UUID providerId) {
    return vmRepository.findBeingCreated(providerId).stream()
        .map(vm -> ProxmoxVmProvider.proxmoxName(vm.getName(), vm.getId()))
        .collect(Collectors.toSet());
  }

  private static String blockedReason(String name, String lock, Set<String> namesBeingCreated) {
    if (namesBeingCreated.contains(name)) {
      return "Muxon is creating a VM with this name. Try again when that is done.";
    }
    return lock == null
        ? null
        : "Proxmox is busy with this VM (" + lock + "). Try again when that is done.";
  }

  private static String nameFor(VmAdoptRequest request, VmDetails found) {
    String name =
        request.getName() == null || request.getName().isBlank()
            ? found.name()
            : request.getName().trim();
    if (name.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException(
          "The VM's name is longer than "
              + MAX_NAME_LENGTH
              + " characters. Give it a shorter one.");
    }
    return name;
  }

  private static VmSpec specOf(VmDetails found, String storageClass) {
    VmSpec spec =
        new VmSpec()
            .compute(new ComputeSpec().cpus(found.cpus()).memorySizeMb(found.memoryMb()))
            .storage(
                new StorageSpec()
                    .disks(
                        found.disks().stream()
                            .map(
                                disk ->
                                    new DiskSpec()
                                        .sizeMb(disk.sizeMb())
                                        .slot(disk.slot())
                                        .fixed(disk.fixed() ? true : null))
                            .toList())
                    .vmStorageClass(
                        storageClass == null || storageClass.isBlank() ? null : storageClass))
            .network(
                new NetworkSpec()
                    .nics(
                        found.nicSlots().stream()
                            .map(
                                slot ->
                                    new NicSpec()
                                        .slot(slot)
                                        .isPrimary(slot.equals(found.nicSlots().getFirst())))
                            .toList()));
    if (found.osType() != null) {
      spec.setOs(new OsSpec().type(OsSpec.TypeEnum.fromValue(found.osType())));
    }
    return spec;
  }

  private UUID nodeId(UUID providerId, String node) {
    return nodeRepository.findByProviderId(providerId).stream()
        .filter(n -> node.equals(n.getExternalId()) || node.equals(n.getName()))
        .map(NodeEntity::getId)
        .findFirst()
        .orElse(null);
  }

  private void audit(String action, VmEntity vm, TenantDatacenterGrantEntity grant) {
    auditService.logAction(
        action,
        currentUser(),
        grant.getTenant(),
        vm.getId(),
        Map.of(
            "name", vm.getName(),
            "externalId", vm.getExternalId(),
            "datacenterId", grant.getDatacenter().getId().toString()));
  }

  private IdpUserEntity currentUser() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof UserPrincipal caller
        ? idpUserRepository.findByExternalId(caller.id()).stream().findFirst().orElse(null)
        : null;
  }

  private static AdoptedVm toApi(VmEntity vm, TenantDatacenterGrantEntity grant) {
    return new AdoptedVm()
        .id(vm.getId())
        .externalId(vm.getExternalId())
        .name(vm.getName())
        .tenantId(grant.getTenant().getId())
        .tenantName(grant.getTenant().getName())
        .tenantDatacenterGrantId(grant.getId())
        .status(com.yorel.muxon.api.model.VmStatus.valueOf(vm.getStatus().name()))
        .powerState(com.yorel.muxon.api.model.VmPowerState.valueOf(vm.getPowerState().name()))
        .adoptedAt(vm.getAdoptedAt().atOffset(ZoneOffset.UTC));
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
