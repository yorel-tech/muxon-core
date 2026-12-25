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
package com.yorel.muxon.integration.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.db.repository.StorageOverrideRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.providers.ProviderContext;
import com.yorel.muxon.providers.VmCreationRequest;
import com.yorel.muxon.providers.VmCreationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.TaskEventQueue;
import com.yorel.muxon.worker.executors.VmTaskExecutor;
import com.yorel.muxon.worker.wiring.TenantAwareVmProviderRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

/**
 * The worker creates a VM on a subnet that it reads from the database, without a transaction around
 * the job. Only the hypervisor and the queues are replaced.
 */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmOnSubnetTest extends StorageIntegrationTestBase {

  @Autowired private JdbcTemplate db;
  @Autowired private VmRepository vms;
  @Autowired private SubnetRepository subnets;
  @Autowired private StorageOverrideRepository storageOverrides;
  @TempDir Path seeds;

  private final UUID providerId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final UUID subnetId = UUID.randomUUID();
  private final UUID vmId = UUID.randomUUID();
  private final CommandQueue commands = mock(CommandQueue.class);
  private final VmProvider hypervisor = mock(VmProvider.class);
  private final NetworkProvider network = mock(NetworkProvider.class);
  private final ProviderContext context = mock(ProviderContext.class);
  private final VmTaskExecutor worker = new VmTaskExecutor();
  private final CommandMessage command =
      CommandMessage.builder()
          .id(UUID.randomUUID())
          .queueType("VM_CREATE_COMMAND")
          .entityId(vmId)
          .build();

  @BeforeEach
  void setUp() {
    UUID clusterId = UUID.randomUUID();
    UUID datacenterId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();
    UUID fabricId = UUID.randomUUID();
    UUID vpcId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint)"
            + " VALUES (?, ?, 'PROXMOX', 'https://pve:8006')",
        providerId,
        "provider-" + providerId);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'cluster')",
        clusterId,
        providerId);
    db.update(
        "INSERT INTO nodes (cluster_id, provider_id, name) VALUES (?, ?, 'pve1'), (?, ?, 'pve2')",
        clusterId,
        providerId,
        clusterId,
        providerId);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenantId, "tenant-" + tenantId);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        grantId,
        tenantId,
        datacenterId);
    db.update(
        "INSERT INTO fabric_network (id, node_cluster_id, name, type, role, external_id)"
            + " VALUES (?, ?, 'fabric', 'VXLAN', 'TENANT_OVERLAY', 'zone1')",
        fabricId,
        clusterId);
    db.update(
        "INSERT INTO vpc (id, tenant_id, name, cidr) VALUES (?, ?, 'app', '10.0.0.0/16')",
        vpcId,
        tenantId);
    db.update(
        "INSERT INTO subnet (id, vpc_id, datacenter_id, fabric_network_id, name, cidr, status,"
            + " provider_handle) VALUES (?, ?, ?, ?, 'web', '10.0.1.0/24', 'ACTIVE', 'mxabcdef')",
        subnetId,
        vpcId,
        datacenterId,
        fabricId);
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, subnet_id)"
            + " VALUES (?, ?, 'web', '{}', 'PENDING', ?)",
        vmId,
        grantId,
        subnetId);
    connectWorker();
  }

  @Test
  void aVmGetsTheNetworkOfItsSubnet() {
    selectNode("pve2");

    worker.execute(command);

    ArgumentCaptor<VmCreationRequest> request = ArgumentCaptor.forClass(VmCreationRequest.class);
    verify(hypervisor).createVm(request.capture());
    assertEquals(
        List.of("mxabcdef"),
        request.getValue().nicAttachments().stream()
            .map(ResolvedNicAttachment::networkName)
            .toList());
    ArgumentCaptor<NicAttachmentRef> nic = ArgumentCaptor.forClass(NicAttachmentRef.class);
    verify(network).resolveNicAttachment(nic.capture());
    assertEquals("10.0.1.0/24", nic.getValue().subnetCidr());
    verify(commands, never()).markFailed(any(), any());
  }

  @Test
  void aNodeOutsideTheClusterOfTheSubnetIsRefused() {
    selectNode("pve9");

    worker.execute(command);

    verify(hypervisor, never()).createVm(any());
    verify(commands).markFailed(eq(command.id()), contains("not a member of the subnet fabric"));
  }

  private void selectNode(String node) {
    // The context names no provider, so the worker takes it from the cluster of the subnet.
    when(context.getMetadata()).thenReturn(Map.of("targetNode", node));
  }

  private void connectWorker() {
    TenantAwareVmProviderRegistry hypervisors = mock(TenantAwareVmProviderRegistry.class);
    TenantAwareNetworkProviderRegistry networks = mock(TenantAwareNetworkProviderRegistry.class);
    when(hypervisors.createContextForTenantDatacenter(grantId)).thenReturn(Optional.of(context));
    when(hypervisors.resolveProviderForTenantDatacenter(grantId))
        .thenReturn(Optional.of(hypervisor));
    when(networks.getNetworkProvider(eq(providerId), any())).thenReturn(network);
    when(hypervisor.id()).thenReturn("proxmox");
    when(hypervisor.createVm(any()))
        .thenReturn(CompletableFuture.completedFuture(VmCreationResult.success("101", null)));
    when(network.resolveNicAttachment(any()))
        .thenReturn(CompletableFuture.completedFuture(ResolvedNicAttachment.vnet("mxabcdef")));
    Map.of(
            "commandQueue", commands,
            "taskEventQueue", mock(TaskEventQueue.class),
            "entityEventQueue", mock(EntityEventQueue.class),
            "vmRepository", vms,
            "subnetRepository", subnets,
            "storageOverrideRepository", storageOverrides,
            "providerRegistry", hypervisors,
            "networkProviders", networks,
            "objectMapper", new ObjectMapper(),
            "seedStoragePath", seeds.toString())
        .forEach((field, value) -> ReflectionTestUtils.setField(worker, field, value));
  }
}
