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
package com.yorel.muxon.services.metrics;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.TenantDatacenterGrantResolver;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import com.yorel.muxon.providers.proxmox.ProxmoxVmMetricsReader;
import com.yorel.muxon.providers.usage.VmUsageSample;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Reads a VM's usage history from its hypervisor. Muxon stores none of it. */
@Service
public class VmMetricsService {

  private final VmRepository vms;
  private final ProviderRepository providers;
  private final TenantDatacenterGrantResolver grantProviders;

  private final TransactionTemplate transaction;

  @Autowired
  public VmMetricsService(
      VmRepository vms,
      ProviderRepository providers,
      TenantDatacenterGrantResolver grantProviders,
      PlatformTransactionManager transactionManager) {
    this.transaction = new TransactionTemplate(transactionManager);
    this.vms = vms;
    this.providers = providers;
    this.grantProviders = grantProviders;
  }

  /**
   * @param range {@code hour}, {@code day} or {@code week}
   * @return samples in time order; empty while the VM is not on a hypervisor yet
   */
  public List<VmUsageSample> read(UUID tenantId, UUID vmId, String range) {
    VmEntity vm =
        vms.findByIdAndTenantId(vmId, tenantId)
            .orElseThrow(() -> new EntityNotFoundException("VM not found"));
    Integer vmid = vmid(vm.getExternalId());
    // The resolver follows lazy references. The transaction ends before the hypervisor is called.
    ProviderEntity provider =
        transaction.execute(
            status ->
                grantProviders
                    .resolveProviderId(vm.getTenantDatacenterGrantId())
                    .flatMap(id -> providers.findById(UUID.fromString(id)))
                    .orElseThrow(
                        () -> new IllegalStateException("No VM provider for this datacenter")));
    if (provider.getType() != ProviderType.PROXMOX) {
      throw new IllegalStateException("Metrics are only available for VMs on Proxmox");
    }
    if (vmid == null) {
      return List.of();
    }
    try {
      return readProxmox(provider, vmid, range);
    } catch (ProxmoxApiException e) {
      // The hypervisor's own message can name hosts, which a tenant has no business knowing.
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "The hypervisor did not return metrics for this VM", e);
    }
  }

  List<VmUsageSample> readProxmox(ProviderEntity provider, int vmid, String range) {
    return ProxmoxVmMetricsReader.connect(
            provider.getEndpoint(), provider.getConnectionCredentials())
        .read(vmid, range);
  }

  private static Integer vmid(String externalId) {
    if (externalId == null || !externalId.matches("\\d{1,9}")) {
      return null;
    }
    return Integer.valueOf(externalId);
  }
}
