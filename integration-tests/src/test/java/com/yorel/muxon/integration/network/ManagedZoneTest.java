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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.db.model.FabricNetworkEntity;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkRole;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkStatus;
import com.yorel.muxon.db.model.FabricNetworkEntity.FabricNetworkType;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.FabricNetworkRepository;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.db.repository.SubnetRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.providers.network.TenantAwareNetworkProviderRegistry;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.scale.FakePveNetwork;
import com.yorel.muxon.services.FabricNetworksService;
import com.yorel.muxon.services.FabricReconcileJob;
import com.yorel.muxon.spi.queue.CommandMessage;
import com.yorel.muxon.spi.queue.CommandQueue;
import com.yorel.muxon.spi.work.ExclusiveWork;
import com.yorel.muxon.worker.executors.FabricNetworkExecutor;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/** Managed VXLAN zones, from the API's service over the queue to a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class ManagedZoneTest extends StorageIntegrationTestBase {

  private static final String CONFIG =
      "{\"schemaVersion\":1,\"realizationMode\":\"SDN\",\"zoneType\":\"vxlan\","
          + "\"underlayBridge\":\"vmbr0\",\"manageZone\":true}";

  @Autowired private JdbcTemplate db;
  @Autowired private FabricNetworksService service;
  @Autowired private FabricReconcileJob job;
  @Autowired private FabricNetworkRepository networks;
  @Autowired private SubnetRepository subnets;
  @Autowired private ProviderRepository providers;
  @Autowired private CommandQueue queue;
  @Autowired private PlatformTransactionManager transactions;

  private final FakePveCluster cluster = new FakePveCluster(Duration.ZERO);
  private final FakePveNetwork proxmox = cluster.network;
  private final UUID providerId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private FabricNetworkExecutor worker;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    db.update("DELETE FROM fabric_network WHERE managed_zone");
    UUID clusterId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint) VALUES (?, ?, 'PROXMOX', ?)",
        providerId,
        "provider-" + providerId,
        "https://127.0.0.1:" + cluster.port());
    ProviderEntity provider = providers.findById(providerId).orElseThrow();
    provider.setCredentials(
        Map.of(
            "username", "root@pam",
            "password", "secret",
            "tlsFingerprint", cluster.fingerprint()));
    providers.save(provider);
    db.update(
        "INSERT INTO node_clusters (id, provider_id, name) VALUES (?, ?, 'cluster')",
        clusterId,
        providerId);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    worker =
        new FabricNetworkExecutor(
            networks,
            subnets,
            queue,
            transactions,
            new TenantAwareNetworkProviderRegistry(),
            ExclusiveWork.withinProcess());
  }

  @AfterEach
  void tearDown() {
    cluster.close();
  }

  private UUID create() {
    FabricNetworkEntity created =
        service.create(
            datacenterId,
            "overlay",
            FabricNetworkType.VXLAN,
            FabricNetworkRole.TENANT_OVERLAY,
            null,
            null,
            CONFIG);
    assertEquals(FabricNetworkStatus.INACTIVE, created.getStatus());
    return created.getId();
  }

  /** Carries out what is in the queue, without what is to be tried again later. */
  private void work() {
    List<CommandMessage> commands = queue.pollCommands(EntityType.FABRIC_NETWORK, 10);
    assertFalse(commands.isEmpty());
    commands.forEach(worker::execute);
  }

  private FabricNetworkEntity network(UUID id) {
    return networks.findById(id).orElseThrow();
  }

  private Set<String> peers(UUID id) {
    Map<String, Object> zone = proxmox.runningZones().get(network(id).getExternalId());
    assertNotNull(zone, "the nodes do not run the zone");
    return Set.copyOf(Arrays.asList(zone.get("peers").toString().split(",")));
  }

  private UUID subnet(UUID networkId) {
    UUID tenantId = UUID.randomUUID();
    UUID vpcId = UUID.randomUUID();
    UUID subnetId = UUID.randomUUID();
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenantId, "tenant-" + tenantId);
    db.update(
        "INSERT INTO vpc (id, tenant_id, name, cidr) VALUES (?, ?, 'vpc', '10.0.0.0/16')",
        vpcId,
        tenantId);
    db.update(
        "INSERT INTO subnet (id, vpc_id, datacenter_id, fabric_network_id, name, cidr, gateway_ip)"
            + " VALUES (?, ?, ?, ?, 'web', '10.0.1.0/24', '10.0.1.1')",
        subnetId,
        vpcId,
        datacenterId,
        networkId);
    return subnetId;
  }

  @Test
  void aNewNetworkIsUsableOnceEveryNodeHasTheZone() {
    UUID id = create();
    assertTrue(service.findActiveTenantOverlayNetworks(datacenterId).isEmpty());

    work();

    FabricNetworkEntity network = network(id);
    assertEquals(FabricNetworkStatus.ACTIVE, network.getStatus());
    assertEquals(1450, network.getZoneMtu());
    assertNull(network.getLastError());
    assertEquals(Set.of("192.168.0.1", "192.168.0.2", "192.168.0.3"), peers(id));
    assertEquals(1, proxmox.firewallRules().size());
    assertEquals("4789", proxmox.firewallRules().getFirst().get("dport"));
    assertEquals(1, service.findActiveTenantOverlayNetworks(datacenterId).size());
  }

  @Test
  void aNodeThatJoinsBecomesAPeer() {
    UUID id = create();
    work();
    int applies = proxmox.applies();

    job.reconcileAll();
    work();
    assertEquals(applies, proxmox.applies(), "nothing had changed");

    proxmox.addNode("pve4");
    job.reconcileAll();
    work();

    assertTrue(peers(id).contains("192.168.0.4"));
    assertTrue(proxmox.firewallRules().getFirst().get("source").toString().contains("192.168.0.4"));
    assertEquals(1, proxmox.firewallRules().size());
    assertEquals("192.168.0.4", network(id).getZonePeers().get("pve4"));
  }

  @Test
  void anOfflineNodeStaysAPeerAndARemovedOneDoesNot() {
    UUID id = create();
    work();

    proxmox.setOnline("pve2", false);
    proxmox.removeNode("pve3");
    job.reconcileAll();
    work();

    assertEquals(Set.of("192.168.0.1", "192.168.0.2"), peers(id));
    assertEquals(FabricNetworkStatus.ACTIVE, network(id).getStatus());
  }

  @Test
  void aNodeWithoutAnAddressIsReportedUntilItHasOne() {
    proxmox.setBridgeAddress("pve2", null);
    UUID id = create();
    work();

    assertEquals(FabricNetworkStatus.INACTIVE, network(id).getStatus());
    assertTrue(network(id).getLastError().contains("'pve2' has no IPv4 address on bridge 'vmbr0'"));
    assertTrue(proxmox.configuredZones().isEmpty());

    proxmox.setBridgeAddress("pve2", "192.168.0.2");
    assertNull(service.provisionAgain(datacenterId, id).getLastError());
    work();

    assertEquals(FabricNetworkStatus.ACTIVE, network(id).getStatus());
  }

  @Test
  void aMissingRightIsReported() {
    proxmox.takeRight("SDN.Allocate");
    UUID id = create();
    work();

    assertTrue(network(id).getLastError().contains("SDN.Allocate"));
    assertTrue(proxmox.configuredZones().isEmpty());
  }

  @Test
  void aZoneOfAnAdministratorIsNotTouched() {
    UUID id = create();
    String name = network(id).getExternalId();
    proxmox.addZone(name, "vxlan");
    work();

    assertTrue(network(id).getLastError().contains(name));
    assertFalse(network(id).isZoneClaimed());

    service.delete(datacenterId, id);
    work();

    assertFalse(networks.existsById(id));
    assertTrue(proxmox.configuredZones().containsKey(name));
  }

  @Test
  void aCreationThatStoppedBeforeTheApplyContinues() {
    AtomicBoolean fail = new AtomicBoolean(true);
    cluster.onRequest(
        request -> {
          if (request.equals("PUT /cluster/sdn") && fail.getAndSet(false)) {
            throw new IllegalStateException("the worker lost the cluster");
          }
        },
        request -> {});
    UUID id = create();
    work();
    String name = network(id).getExternalId();
    assertEquals(FabricNetworkStatus.INACTIVE, network(id).getStatus());
    assertTrue(proxmox.configuredZones().containsKey(name));
    assertTrue(proxmox.runningZones().isEmpty());

    service.provisionAgain(datacenterId, id);
    work();

    assertEquals(FabricNetworkStatus.ACTIVE, network(id).getStatus());
    assertEquals(Set.of(name), proxmox.runningZones().keySet());
    assertEquals(1, proxmox.firewallRules().size());
  }

  @Test
  void aNetworkWithASubnetIsNotDeleted() {
    UUID id = create();
    work();
    UUID subnetId = subnet(id);

    assertTrue(
        assertThrows(IllegalStateException.class, () -> service.delete(datacenterId, id))
            .getMessage()
            .contains("1 subnet uses"));
    assertEquals(FabricNetworkStatus.ACTIVE, network(id).getStatus());

    db.update("DELETE FROM subnet WHERE id = ?", subnetId);
    proxmox.addFirewallRule("of the administrator");
    service.delete(datacenterId, id);
    assertTrue(network(id).isDeleting());
    work();

    assertFalse(networks.existsById(id));
    assertTrue(proxmox.runningZones().isEmpty());
    assertEquals(
        List.of("of the administrator"),
        proxmox.firewallRules().stream().map(rule -> rule.get("comment")).toList());
  }

  @Test
  void aNetworkWithAnExistingZoneIsOnlyARecord() {
    proxmox.addZone("lab", "vxlan");
    FabricNetworkEntity network =
        service.create(
            datacenterId,
            "existing",
            FabricNetworkType.VXLAN,
            FabricNetworkRole.TENANT_OVERLAY,
            "lab",
            null,
            CONFIG.replace("\"manageZone\":true", "\"zoneId\":\"lab\""));
    assertEquals(FabricNetworkStatus.ACTIVE, network.getStatus());

    job.reconcileAll();
    service.delete(datacenterId, network.getId());

    assertFalse(networks.existsById(network.getId()));
    assertTrue(queue.pollCommands(EntityType.FABRIC_NETWORK, 10).isEmpty());
    assertTrue(proxmox.configuredZones().containsKey("lab"));
  }
}
