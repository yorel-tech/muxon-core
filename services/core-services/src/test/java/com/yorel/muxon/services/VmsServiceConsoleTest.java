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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.config.MuxonConsoleProperties;
import com.yorel.muxon.db.model.ConsoleSessionEntity;
import com.yorel.muxon.db.model.ConsoleSessionStatus;
import com.yorel.muxon.db.model.TenantDatacenterGrantEntity;
import com.yorel.muxon.db.model.TenantEntity;
import com.yorel.muxon.db.model.UserRoleBindingViewEntity;
import com.yorel.muxon.db.model.VmEntity;
import com.yorel.muxon.db.repository.ConsoleSessionRepository;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.UserRoleBindingViewRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.db.resolver.TransactionalGrantProviderResolver;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

/** VM console: every open gets a new connection from the hypervisor. */
class VmsServiceConsoleTest {

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void reopeningResolvesAgainEvenAtTheSessionLimit() {
    UUID tenantId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID vmId = UUID.randomUUID();
    UUID grantId = UUID.randomUUID();

    VmEntity vm = mock(VmEntity.class);
    when(vm.getId()).thenReturn(vmId);
    when(vm.getStatus()).thenReturn(VmStatus.ACTIVE);
    when(vm.getTenantDatacenterGrantId()).thenReturn(grantId);
    VmRepository vms = mock(VmRepository.class);
    when(vms.findByIdAndTenantId(vmId, tenantId)).thenReturn(Optional.of(vm));

    TenantDatacenterGrantEntity grant = mock(TenantDatacenterGrantEntity.class);
    TenantEntity tenant = mock(TenantEntity.class);
    when(tenant.getId()).thenReturn(tenantId);
    when(grant.getTenant()).thenReturn(tenant);
    TenantDatacenterGrantRepository grants = mock(TenantDatacenterGrantRepository.class);
    when(grants.findById(grantId)).thenReturn(Optional.of(grant));

    UserRoleBindingViewEntity binding = mock(UserRoleBindingViewEntity.class);
    when(binding.getUserId()).thenReturn(userId);
    UserRoleBindingViewRepository bindings = mock(UserRoleBindingViewRepository.class);
    when(bindings.findByExternalId("subject")).thenReturn(List.of(binding));
    SecurityContextHolder.getContext()
        .setAuthentication(
            new TestingAuthenticationToken(new UserPrincipal("subject", "kim", List.of()), null));

    ConsoleSessionEntity open = new ConsoleSessionEntity();
    open.setTenantId(tenantId);
    open.setStatus(ConsoleSessionStatus.ACTIVE);
    open.setExpiresAt(Instant.now().plusSeconds(600));
    ConsoleSessionRepository sessions = mock(ConsoleSessionRepository.class);
    when(sessions.findByVmIdAndUserId(vmId, userId)).thenReturn(Optional.of(open));
    when(sessions.countByUserIdAndStatusAndExpiresAtAfter(
            eq(userId), eq(ConsoleSessionStatus.ACTIVE), any()))
        .thenReturn(1L);
    MuxonConsoleProperties properties = new MuxonConsoleProperties();
    properties.setMaxSessionsPerUser(1);

    TransactionalGrantProviderResolver providers = mock(TransactionalGrantProviderResolver.class);
    when(providers.resolveProviderId(grantId))
        .thenReturn(Optional.of(UUID.randomUUID().toString()));
    IllegalStateException resolveStarted = new IllegalStateException("resolve started");
    CommandQueue queue = mock(CommandQueue.class);
    when(queue.sendCommand(any())).thenThrow(resolveStarted);

    VmsService service = new VmsService();
    ReflectionTestUtils.setField(service, "vmRepository", vms);
    ReflectionTestUtils.setField(service, "tenantDatacenterGrantRepository", grants);
    ReflectionTestUtils.setField(service, "userRoleBindingViewRepository", bindings);
    ReflectionTestUtils.setField(service, "consoleSessionRepository", sessions);
    ReflectionTestUtils.setField(service, "muxonConsoleProperties", properties);
    ReflectionTestUtils.setField(service, "grantProviderResolver", providers);
    ReflectionTestUtils.setField(service, "commandQueue", queue);

    assertSame(
        resolveStarted,
        assertThrows(IllegalStateException.class, () -> service.getVmConsole(tenantId, vmId)));
  }
}
