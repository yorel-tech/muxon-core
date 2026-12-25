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
package com.yorel.muxon.integration.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.AdoptedVm;
import com.yorel.muxon.api.model.UnmanagedVm;
import com.yorel.muxon.api.model.VmAdoptRequest;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.TenantQuotaService;
import com.yorel.muxon.services.VmAdoptionService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Adopting and releasing VMs with a real database and an HTTP server that answers as Proxmox. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmAdoptionTest extends StorageIntegrationTestBase {

  private static final Map<String, String> PROXMOX =
      Map.of(
          "/api2/json/cluster/resources?type=vm",
          """
          [{"type":"qemu","vmid":100,"name":"web","node":"pve1","status":"running","maxcpu":2,
            "maxmem":2147483648},
           {"type":"qemu","vmid":101,"name":"db","node":"pve1","status":"stopped","maxcpu":1,
            "maxmem":1073741824}]
          """,
          "/api2/json/nodes/pve1/qemu/100/status/current",
          "{\"status\":\"running\"}",
          "/api2/json/nodes/pve1/qemu/100/config",
          """
          {"name":"web","cores":2,"memory":"2048","ostype":"l26","boot":"order=scsi0",
           "scsi0":"local-lvm:vm-100-disk-0,size=10G",
           "scsi2":"local-lvm:vm-100-disk-1,size=1G","net0":"virtio,bridge=vmbr0"}
          """);

  @Autowired private JdbcTemplate db;
  @Autowired private ProviderRepository providers;
  @Autowired private VmAdoptionService adoption;
  @Autowired private VmsService vmsService;
  @Autowired private TenantQuotaService quota;

  private final UUID providerId = UUID.randomUUID();
  private final UUID clusterId = UUID.randomUUID();
  private final UUID datacenterId = UUID.randomUUID();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID grantId = UUID.randomUUID();
  private final ConcurrentLinkedQueue<String> methods = new ConcurrentLinkedQueue<>();
  private HttpServer proxmox;

  @BeforeEach
  void setUp() throws Exception {
    proxmox = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    proxmox.createContext(
        "/",
        exchange -> {
          methods.add(exchange.getRequestMethod());
          String data = PROXMOX.get(exchange.getRequestURI().toString());
          byte[] body = ("{\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(data == null ? 500 : 200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    proxmox.start();

    db.update(
        "INSERT INTO providers (id, name, type, endpoint) VALUES (?, ?, 'PROXMOX', ?)",
        providerId,
        "provider-" + providerId,
        "http://127.0.0.1:" + proxmox.getAddress().getPort());
    // Through the entity, which encrypts the credentials.
    ProviderEntity provider = providers.findById(providerId).orElseThrow();
    provider.setCredentials(Map.of("apiToken", "root@pam!test=secret"));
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
    access(tenantId, grantId);
  }

  @AfterEach
  void onlyReadsProxmox() {
    proxmox.stop(0);
    assertTrue(methods.stream().allMatch("GET"::equals), () -> "Requests: " + methods);
  }

  @Test
  void adoptedVmBelongsToTheTenantUntilItIsReleased() {
    assertEquals(List.of("100", "101"), unmanaged());

    AdoptedVm adopted = adoption.adopt(datacenterId, request(grantId));

    assertEquals(List.of("101"), unmanaged());
    assertEquals(
        List.of(adopted.getId()),
        adoption.listAdopted(datacenterId).stream().map(AdoptedVm::getId).toList());
    var vm = vmsService.getVm(tenantId, adopted.getId());
    assertEquals("web", vm.getName());
    assertEquals(10 * 1024, vm.getSpec().getStorage().getDisks().getFirst().getSizeMb());
    assertEquals(2, vm.getSpec().getStorage().getDisks().get(1).getSlot());
    assertEquals(2, quota.getUsage(grantId).cpus());
    assertEquals(1, auditEntries("vm:adopt"));

    adoption.release(datacenterId, adopted.getId());

    assertEquals(List.of("100", "101"), unmanaged());
    assertEquals(0, quota.getUsage(grantId).vms());
    assertEquals(1, auditEntries("vm:release"));
  }

  @Test
  void aVmIsAdoptedOnceWhenTwoTenantsGetItAtTheSameTime() throws Exception {
    UUID otherGrant = UUID.randomUUID();
    access(UUID.randomUUID(), otherGrant);
    List<Callable<AdoptedVm>> both =
        List.of(
            () -> adoption.adopt(datacenterId, request(grantId)),
            () -> adoption.adopt(datacenterId, request(otherGrant)));

    int refused = 0;
    try (var threads = Executors.newFixedThreadPool(2)) {
      for (Future<AdoptedVm> result : threads.invokeAll(both)) {
        try {
          result.get();
        } catch (ExecutionException e) {
          assertEquals("Muxon already manages VM 100", e.getCause().getMessage());
          refused++;
        }
      }
    }

    assertEquals(1, refused);
    assertEquals(1, adoption.listAdopted(datacenterId).size());
  }

  @Test
  void limitsApply() {
    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"maxStorageGb\": 9}' WHERE id = ?",
        grantId);

    assertThrows(
        QuotaExceededException.class, () -> adoption.adopt(datacenterId, request(grantId)));

    assertEquals(List.of(), adoption.listAdopted(datacenterId));
  }

  @Test
  void aVmBeingCreatedCannotBeAdoptedAndADeletedOneDoesNotHoldItsId() {
    vm("db", "PENDING", null);
    vm("old", "DELETED", "100");

    List<UnmanagedVm> found = adoption.listUnmanaged(datacenterId);

    assertEquals(List.of("100", "101"), found.stream().map(UnmanagedVm::getExternalId).toList());
    assertNull(found.get(0).getBlockedReason());
    assertTrue(found.get(1).getBlockedReason().startsWith("Muxon is creating"));
    assertEquals("web", adoption.adopt(datacenterId, request(grantId)).getName());
  }

  private List<String> unmanaged() {
    return adoption.listUnmanaged(datacenterId).stream().map(UnmanagedVm::getExternalId).toList();
  }

  private static VmAdoptRequest request(UUID grantId) {
    return new VmAdoptRequest().externalId("100").tenantDatacenterGrantId(grantId);
  }

  private int auditEntries(String action) {
    return db.queryForObject(
        "SELECT count(*) FROM audit_logs WHERE action = ? AND tenant_id = ?",
        Integer.class,
        action,
        tenantId);
  }

  private void access(UUID tenant, UUID grant) {
    db.update("INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "tenant-" + tenant);
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)",
        grant,
        tenant,
        datacenterId);
  }

  private void vm(String name, String status, String externalId) {
    db.update(
        "INSERT INTO vms (tenant_datacenter_grant_id, name, spec, status, external_id)"
            + " VALUES (?, ?, '{}', CAST(? AS vm_status), ?)",
        grantId,
        name,
        status,
        externalId);
  }
}
