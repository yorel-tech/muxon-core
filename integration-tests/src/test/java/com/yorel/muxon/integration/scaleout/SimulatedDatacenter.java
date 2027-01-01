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
package com.yorel.muxon.integration.scaleout;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.events.EntityEventProcessor;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/** A tenant with a datacenter on a simulated Proxmox cluster. */
final class SimulatedDatacenter {

  final UUID providerId = UUID.randomUUID();
  final UUID grantId = UUID.randomUUID();
  final UUID tenantId = UUID.randomUUID();
  final UUID datacenterId = UUID.randomUUID();
  private final JdbcTemplate db;
  private final CommandQueue commands;
  private final EntityEventProcessor events;

  SimulatedDatacenter(ApplicationContext core, FakePveCluster proxmox) {
    db = core.getBean(JdbcTemplate.class);
    commands = core.getBean(CommandQueue.class);
    events = core.getBean(EntityEventProcessor.class);
    ProviderRepository providers = core.getBean(ProviderRepository.class);
    UUID clusterId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint) VALUES (?, ?, 'PROXMOX', ?)",
        providerId,
        "provider-" + providerId,
        "https://127.0.0.1:" + proxmox.port());
    // Through the entity, which encrypts the credentials.
    ProviderEntity provider = providers.findById(providerId).orElseThrow();
    provider.setCredentials(
        Map.of(
            "username", "root@pam",
            "password", "secret",
            "tlsFingerprint", proxmox.fingerprint()));
    providers.save(provider);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'cluster')",
        clusterId,
        providerId);
    for (String node : FakePveCluster.NODES) {
      db.update(
          "INSERT INTO nodes (cluster_id, provider_id, name, external_id, status)"
              + " VALUES (?, ?, ?, ?, 'READY')",
          clusterId,
          providerId,
          node,
          node);
    }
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
  }

  /** Tells Muxon about another address of the cluster. */
  void addAddress(ApplicationContext core, FakePveCluster proxmox, int port) {
    ProviderRepository providers = core.getBean(ProviderRepository.class);
    ProviderEntity provider = providers.findById(providerId).orElseThrow();
    provider.setAdditionalEndpoints(
        List.of(
            new ProviderEntity.AdditionalEndpoint(
                "https://127.0.0.1:" + port, proxmox.fingerprint())));
    providers.save(provider);
  }

  /** Stores a VM and the command that creates it. */
  UUID requestVm(String name) {
    UUID vmId = storeVm(name);
    send("VM_CREATE_COMMAND", vmId);
    return vmId;
  }

  UUID storeVm(String name) {
    UUID vmId = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status)"
            + " VALUES (?, ?, ?, ?::jsonb, 'PENDING')",
        vmId,
        grantId,
        name,
        "{\"compute\":{\"cpus\":1,\"memorySizeMb\":512},"
            + "\"storage\":{\"disks\":[{\"sizeMb\":1024}]}}");
    return vmId;
  }

  void send(String command, UUID vmId) {
    commands.sendCommand(
        CommandMessage.builder()
            .queueType(command)
            .entityType(EntityType.VM)
            .entityId(vmId)
            .source("test")
            .actorType("USER")
            .build());
  }

  String status(UUID vmId) {
    events.processEntityEvents();
    return db.queryForList("SELECT status FROM vms WHERE id = ?", String.class, vmId).stream()
        .findFirst()
        .orElse("GONE");
  }

  void awaitStatus(List<UUID> vms, String status, Duration timeout, Supplier<String> details) {
    Waiting.until(
        "VMs to become " + status,
        timeout,
        () -> vms.stream().allMatch(vm -> status.equals(status(vm))),
        () ->
            vms.stream().map(this::status).toList()
                + "\n"
                + db.queryForList("SELECT * FROM orchestrator_queue ORDER BY seq")
                + "\n"
                + details.get());
  }
}
