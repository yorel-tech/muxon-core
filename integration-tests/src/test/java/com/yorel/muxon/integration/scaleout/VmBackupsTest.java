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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.db.repository.TenantDatacenterGrantRepository;
import com.yorel.muxon.db.repository.VmRepository;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.providers.backup.BackupContents;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.scale.FakePveCluster.StoredBackup;
import com.yorel.muxon.services.TenantQuotaService;
import com.yorel.muxon.services.VmBackupService;
import com.yorel.muxon.services.VmDayTwoService;
import com.yorel.muxon.services.VmsService;
import com.yorel.muxon.services.leases.LeaseService;
import com.yorel.muxon.web.exceptions.QuotaExceededException;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Backups and restores from Core over an orchestrator to a simulated Proxmox cluster. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class VmBackupsTest extends StorageIntegrationTestBase {

  private static final Duration PATIENCE = Duration.ofSeconds(45);

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private GrpcChannelFactory channels;
  @Autowired private ObjectMapper json;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofSeconds(1));
  private SimulatedDatacenter datacenter;
  private static OrchestratorProcess worker;
  private ManagedChannel channel;
  private UUID vm;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
    vm = datacenter.requestVm("web");
    datacenter.awaitStatus(List.of(vm), "ACTIVE", PATIENCE, worker()::log);
  }

  @AfterEach
  void stop() {
    if (channel != null) {
      channel.shutdownNow();
    }
    proxmox.close();
  }

  @AfterAll
  static void stopWorker() {
    if (worker != null) {
      worker.close();
    }
  }

  private OrchestratorProcess worker() {
    if (worker == null || !worker.isAlive()) {
      worker = new OrchestratorProcess(core.getEnvironment()).awaitStart();
    }
    return worker;
  }

  /** The service of Core, connected to the worker of this test. */
  private VmBackupService service() {
    if (channel != null) {
      channel.shutdownNow();
    }
    channel = channels.createChannel("localhost:" + worker().port());
    return new VmBackupService(
        core.getBean(VmRepository.class),
        core.getBean(TenantDatacenterGrantRepository.class),
        core.getBean(TenantQuotaService.class),
        core.getBean(VmsService.class),
        core.getBean(VmDayTwoService.class),
        core.getBean(LeaseService.class),
        VMWorkflowServiceGrpc.newBlockingStub(channel),
        json,
        core.getBean(PlatformTransactionManager.class));
  }

  @Test
  void aVmIsBackedUpRestoredOverItselfAndCopied() {
    UUID manual = UUID.randomUUID();
    awaitJob(
        service()
            .backUp(
                datacenter.tenantId,
                vm,
                datacenter.providerId,
                new VmBackupService.NewBackup(manual, FakePveCluster.BACKUPS, true),
                () -> {},
                () -> {}),
        "COMPLETED");

    StoredBackup backup = proxmox.backups().getFirst();
    assertTrue(backup.notes().contains(manual.toString()));
    JsonNode made = event("vm.backup.finished");
    assertEquals(manual.toString(), made.path("backup_id").asString());
    assertEquals(backup.volume(), made.path("volume").asString());

    // A running VM is not replaced.
    VmBackupService.Source source =
        new VmBackupService.Source(
            UUID.randomUUID(), datacenter.providerId, backup.volume(), contents(4));
    assertThrows(IllegalStateException.class, () -> restoreOver(source, null));
    datacenter.send("VM_STOP_COMMAND", vm);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker()::log);
    db.update(
        "INSERT INTO vm_snapshots (id, vm_id, name, status, vm_spec) VALUES"
            + " (gen_random_uuid(), ?, 'before', 'AVAILABLE', '{}'::jsonb)",
        vm);

    UUID safety = UUID.randomUUID();
    proxmox.addDisk(100, "ceph:vm-100-disk-1");
    awaitJob(restoreOver(source, safety), "COMPLETED");
    // The backup is from before the disk, which must not stay behind unseen.
    assertEquals(Map.of(), proxmox.addedDisk(100));
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker()::log);

    assertEquals(2, proxmox.backups().size());
    assertEquals(4, spec(vm).path("compute").path("cpus").asInt());
    assertNull(reserved(vm));
    assertEquals(0, count("SELECT count(*) FROM vm_snapshots WHERE vm_id = ?", vm));
    // The VM has its name again, and not that in the backup.
    assertEquals(List.of("web"), proxmox.vmNames());

    VmBackupService.Started copy = restoreAsNew(source, "web-old", true);
    awaitJob(copy.jobId(), "COMPLETED");
    datacenter.awaitStatus(List.of(copy.vmId()), "ACTIVE", PATIENCE, worker()::log);
    assertEquals(List.of("web", "web-old"), proxmox.vmNames());
    assertEquals(4, spec(copy.vmId()).path("compute").path("cpus").asInt());

    awaitJob(
        service().deleteBackup(vm, datacenter.providerId, manual, backup.volume()), "COMPLETED");
    assertEquals(Set.of(backup.volume()), proxmox.deletedVolumes());
    assertEquals(Set.of(), proxmox.unknownRequests());
  }

  @Test
  void aWorkerThatTakesOverFollowsTheRestoreThatRuns() {
    StoredBackup backup = backUp();
    db.update(
        "INSERT INTO held_vm_numbers (provider_id, vm_number) VALUES (?, 101)",
        datacenter.providerId);
    OrchestratorProcess doomed = worker();
    AtomicBoolean killed = new AtomicBoolean();
    proxmox.onRequest(
        request -> {},
        request -> {
          if (request.matches("GET /nodes/[^/]+/tasks/[^/]+qmrestore[^/]+/status")
              && killed.compareAndSet(false, true)) {
            doomed.kill();
          }
        });

    VmBackupService.Started copy =
        restoreAsNew(
            new VmBackupService.Source(
                UUID.randomUUID(), datacenter.providerId, backup.volume(), contents(1)),
            "copy",
            false);
    doomed.awaitExit();
    datacenter.awaitStatus(List.of(copy.vmId()), "STOPPED", PATIENCE, worker()::log);

    assertEquals(List.of("copy", "web"), proxmox.vmNames());
    // 100 is the VM, and 101 has backups of a VM that is gone.
    assertEquals(
        "102",
        db.queryForObject("SELECT external_id FROM vms WHERE id = ?", String.class, copy.vmId()));
  }

  @Test
  void aFailedRestoreAndAFullQuotaLeaveNothing() {
    VmBackupService.Source gone =
        new VmBackupService.Source(
            UUID.randomUUID(),
            datacenter.providerId,
            FakePveCluster.BACKUPS + ":backup/gone",
            contents(1));
    VmBackupService.Started copy = restoreAsNew(gone, "copy", false);
    awaitJob(copy.jobId(), "FAILED");
    datacenter.awaitStatus(List.of(copy.vmId()), "ERROR", PATIENCE, worker()::log);
    assertEquals(List.of("web"), proxmox.vmNames());

    datacenter.send("VM_STOP_COMMAND", vm);
    datacenter.awaitStatus(List.of(vm), "STOPPED", PATIENCE, worker()::log);
    awaitJob(restoreOver(gone, null), "FAILED");
    // Proxmox refused before it touched the disks.
    assertEquals("STOPPED", datacenter.status(vm));
    assertNull(reserved(vm));

    db.update(
        "UPDATE tenant_datacenter_grants SET limits = '{\"maxCpus\": 3}'::jsonb WHERE id = ?",
        datacenter.grantId);
    VmBackupService.Source large =
        new VmBackupService.Source(UUID.randomUUID(), datacenter.providerId, "x:y", contents(8));
    assertThrows(QuotaExceededException.class, () -> restoreAsNew(large, "large", false));
    assertThrows(QuotaExceededException.class, () -> restoreOver(large, null));
    assertEquals(
        0,
        count(
            "SELECT count(*) FROM vms WHERE name = ? AND tenant_datacenter_grant_id = ?",
            "large",
            datacenter.grantId));
  }

  @Test
  void aChangeDuringAScheduledBackupLeavesTheVmAsItIs() {
    proxmox.backUpForever(100, true);

    datacenter.send("VM_STOP_COMMAND", vm);
    Waiting.until(
        "the command to fail",
        PATIENCE,
        () -> count("SELECT count(*) FROM orchestrator_queue WHERE status::text = ?", "FAILED") > 0,
        worker()::log);

    assertEquals("ACTIVE", datacenter.status(vm));
    assertEquals(
        "A backup of this VM is running. Try again when it is done.",
        db.queryForObject(
            "SELECT error_message FROM orchestrator_queue WHERE status::text = 'FAILED'",
            String.class));
  }

  private StoredBackup backUp() {
    awaitJob(
        service()
            .backUp(
                datacenter.tenantId,
                vm,
                datacenter.providerId,
                new VmBackupService.NewBackup(UUID.randomUUID(), FakePveCluster.BACKUPS, true),
                () -> {},
                () -> {}),
        "COMPLETED");
    return proxmox.backups().getFirst();
  }

  private UUID restoreOver(VmBackupService.Source source, UUID safety) {
    return service()
        .restoreOver(
            datacenter.tenantId,
            vm,
            source,
            safety == null
                ? null
                : new VmBackupService.NewBackup(safety, FakePveCluster.BACKUPS, true),
            found -> {},
            () -> {});
  }

  private VmBackupService.Started restoreAsNew(
      VmBackupService.Source source, String name, boolean start) {
    return service()
        .restoreAsNew(
            datacenter.tenantId,
            source,
            new VmBackupService.NewVm(
                datacenter.grantId,
                name,
                null,
                null,
                List.of(),
                null,
                null,
                start,
                Map.of(),
                null));
  }

  private static BackupContents contents(int cpus) {
    return new BackupContents(
        "inside", cpus, 1024, List.of(new BackupContents.Disk(0, 2048, false)), 0, null, null);
  }

  private void awaitJob(UUID jobId, String status) {
    Waiting.until(
        "job " + jobId + " to be " + status,
        PATIENCE,
        () -> {
          datacenter.status(vm);
          return count(
                  "SELECT count(*) FROM jobs WHERE id = ? AND status::text IN"
                      + " ('COMPLETED', 'FAILED')",
                  jobId)
              == 1;
        },
        worker()::log);
    assertEquals(
        status,
        db.queryForObject("SELECT status::text FROM jobs WHERE id = ?", String.class, jobId),
        worker()::log);
  }

  private int count(String sql, Object... arguments) {
    return db.queryForObject(sql, Integer.class, arguments);
  }

  private JsonNode event(String type) {
    return json.readTree(
        db.queryForObject(
            "SELECT payload::text FROM orchestrator_queue WHERE queue_type = ?",
            String.class,
            type));
  }

  private JsonNode spec(UUID id) {
    return json.readTree(
        db.queryForObject("SELECT spec::text FROM vms WHERE id = ?", String.class, id));
  }

  private String reserved(UUID id) {
    return db.queryForObject("SELECT reserved_spec::text FROM vms WHERE id = ?", String.class, id);
  }
}
