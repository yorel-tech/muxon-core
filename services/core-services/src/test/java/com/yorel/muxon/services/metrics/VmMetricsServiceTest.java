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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.providers.TenantDatacenterGrantResolver;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import com.yorel.muxon.providers.usage.VmUsageSample;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

class VmMetricsServiceTest {

  private final UUID tenant = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();
  private final UUID grant = UUID.randomUUID();
  private final UUID providerId = UUID.randomUUID();
  private final VmEntity vm = new VmEntity();
  private final ProviderEntity provider = new ProviderEntity();
  private RuntimeException failure;
  private VmMetricsService service;

  @BeforeEach
  void setUp() {
    vm.setTenantDatacenterGrantId(grant);
    vm.setExternalId("100");
    provider.setType(ProviderType.PROXMOX);
    VmRepository vms = mock(VmRepository.class);
    when(vms.findByIdAndTenantId(vmId, tenant)).thenReturn(Optional.of(vm));
    ProviderRepository providers = mock(ProviderRepository.class);
    when(providers.findById(providerId)).thenReturn(Optional.of(provider));
    TenantDatacenterGrantResolver resolver = mock(TenantDatacenterGrantResolver.class);
    when(resolver.resolveProviderId(grant)).thenReturn(Optional.of(providerId.toString()));
    service =
        new VmMetricsService(vms, providers, resolver, mock(PlatformTransactionManager.class)) {
          @Override
          List<VmUsageSample> readProxmox(ProviderEntity p, int vmid, String range) {
            if (failure != null) {
              throw failure;
            }
            assertEquals(100, vmid);
            return List.of(new VmUsageSample(null, 1.0, null, null, null, null, null, null));
          }
        };
  }

  @Test
  void readsTheVmFromItsProvider() {
    assertEquals(1, service.read(tenant, vmId, "hour").size());
  }

  @Test
  void anotherTenantDoesNotFindTheVm() {
    assertThrows(
        EntityNotFoundException.class, () -> service.read(UUID.randomUUID(), vmId, "hour"));
  }

  @Test
  void aVmThatIsNotOnAHypervisorYetHasNoSamples() {
    vm.setExternalId(null);
    assertTrue(service.read(tenant, vmId, "hour").isEmpty());
  }

  @Test
  void onlyProxmoxKeepsHistory() {
    provider.setType(ProviderType.LIBVIRT);
    assertThrows(IllegalStateException.class, () -> service.read(tenant, vmId, "hour"));
  }

  @Test
  void theHypervisorsOwnErrorIsNotShown() {
    failure =
        new ProxmoxApiException(
            ProxmoxApiException.Kind.SERVER_ERROR, 500, "pve1.internal said no");
    var refused =
        assertThrows(ResponseStatusException.class, () -> service.read(tenant, vmId, "hour"));
    assertEquals("The hypervisor did not return metrics for this VM", refused.getReason());
  }
}
