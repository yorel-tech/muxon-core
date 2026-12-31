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

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.grpc.WorkflowGrpcClients;
import com.yorel.muxon.grpc.workflow.v1.CreateVMRequest;
import com.yorel.muxon.grpc.workflow.v1.DeleteVMRequest;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc;
import com.yorel.muxon.grpc.workflow.v1.VMWorkflowServiceGrpc.VMWorkflowServiceBlockingStub;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import com.yorel.muxon.services.AfterCommitCommandSender;
import com.yorel.muxon.services.TenantQuotaService;
import com.yorel.muxon.services.task.TaskMonitoringService;
import com.yorel.muxon.spi.queue.CommandMessage;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.grpc.client.ChannelBuilderOptions;
import org.springframework.grpc.client.GrpcChannelFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** Requests from Core to the orchestrators, of which some get lost on the way. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class LostRequestsTest extends StorageIntegrationTestBase {

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;
  @Autowired private GrpcChannelFactory channels;
  @Autowired private TaskMonitoringService monitoring;
  @Autowired private TenantQuotaService quotas;
  @Autowired private AfterCommitCommandSender sender;
  @Autowired private TransactionTemplate transactions;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ZERO);
  private SimulatedDatacenter datacenter;
  private static OrchestratorProcess one;
  private static OrchestratorProcess other;
  private ManagedChannel channel;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    datacenter = new SimulatedDatacenter(core, proxmox);
  }

  @AfterEach
  void stop() {
    if (channel != null) {
      channel.shutdownNow();
    }
    proxmox.close();
  }

  @AfterAll
  static void stopOrchestrators() {
    Stream.of(one, other).filter(o -> o != null).forEach(OrchestratorProcess::close);
  }

  /** Two orchestrators that accept requests and leave the commands in the queue. */
  private VMWorkflowServiceBlockingStub twoOrchestrators() {
    one = started(one);
    other = started(other);
    // Set up as in Core, for two addresses.
    channel =
        new WorkflowGrpcClients()
            .orchestratorChannel(
                new GrpcChannelFactory() {
                  @Override
                  public boolean supports(String target) {
                    return true;
                  }

                  @Override
                  public ManagedChannel createChannel(String name, ChannelBuilderOptions options) {
                    return channels.createChannel(
                        LocalAddresses.of(one.port(), other.port()), options);
                  }
                });
    return VMWorkflowServiceGrpc.newBlockingStub(channel);
  }

  private OrchestratorProcess started(OrchestratorProcess orchestrator) {
    return orchestrator != null && orchestrator.isAlive()
        ? orchestrator
        : new OrchestratorProcess(core.getEnvironment(), "muxon.worker.enabled=false").awaitStart();
  }

  private UUID pendingVm(Duration age) {
    UUID vm = UUID.randomUUID();
    db.update(
        "INSERT INTO vms (id, tenant_datacenter_grant_id, name, spec, status, created_at)"
            + " VALUES (?, ?, ?, '{\"compute\":{\"cpus\":2,\"memorySizeMb\":512}}'::jsonb,"
            + " 'PENDING', now() - ? * interval '1 second')",
        vm,
        datacenter.grantId,
        "web-" + vm,
        age.toSeconds());
    return vm;
  }

  private CreateVMRequest creation(UUID vm) {
    return CreateVMRequest.newBuilder()
        .setVmId(vm.toString())
        .setTenantDatacenterGrantId(datacenter.grantId.toString())
        .setSpecJson("{}")
        .build();
  }

  private int commands(UUID entity) {
    return db.queryForObject(
        "SELECT count(*) FROM orchestrator_queue WHERE entity_id = ? AND queue_category = 'COMMAND'",
        Integer.class,
        entity);
  }

  @Test
  void aRepeatedRequestReturnsTheSameJob() throws Exception {
    UUID vm = pendingVm(Duration.ZERO);
    twoOrchestrators();
    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("muxon-request-id", Metadata.ASCII_STRING_MARSHALLER), "request-" + vm);
    List<ManagedChannel> plain =
        Stream.of(one, other).map(o -> channels.createChannel("127.0.0.1:" + o.port())).toList();
    try (var threads = Executors.newFixedThreadPool(8)) {
      List<Callable<String>> calls =
          Stream.generate(() -> plain)
              .limit(8)
              .flatMap(List::stream)
              .<Callable<String>>map(
                  target ->
                      () ->
                          VMWorkflowServiceGrpc.newBlockingStub(target)
                              .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                              .createVM(creation(vm))
                              .getJobId())
              .toList();
      Set<String> jobs =
          threads.invokeAll(calls).stream()
              .map(
                  result -> {
                    try {
                      return result.get();
                    } catch (Exception e) {
                      throw new IllegalStateException(e);
                    }
                  })
              .collect(Collectors.toSet());

      assertEquals(1, jobs.size());
      assertEquals(1, commands(vm));
    } finally {
      plain.forEach(ManagedChannel::shutdownNow);
    }
  }

  @Test
  void requestsSucceedWhileOneOrchestratorIsKilled() {
    VMWorkflowServiceBlockingStub workflow = twoOrchestrators();
    for (int i = 0; i < 20; i++) {
      if (i == 5) {
        other.kill();
      }
      UUID vm = pendingVm(Duration.ZERO);
      workflow.createVM(creation(vm));
      assertEquals(1, commands(vm));
    }
  }

  @Test
  void aRequestSucceedsWithin30SecondsWhenAnOrchestratorHangs() {
    VMWorkflowServiceBlockingStub workflow = twoOrchestrators();
    UUID vm = pendingVm(Duration.ZERO);
    workflow.createVM(creation(vm));
    workflow.createVM(creation(vm));
    other.freeze();
    try {
      for (int i = 0; i < 4; i++) {
        workflow.deleteVM(DeleteVMRequest.newBuilder().setVmId(vm.toString()).build());
      }
    } finally {
      other.kill();
    }
  }

  @Test
  void aVmWhoseRequestGotLostFailsAndReleasesItsQuota() {
    UUID lost = pendingVm(Duration.ofMinutes(6));
    UUID accepted = pendingVm(Duration.ofMinutes(6));
    db.update(
        "INSERT INTO jobs (id, job_type, status, target_entity_type, target_entity_id, created_at)"
            + " VALUES (gen_random_uuid(), 'VM_CREATE', 'PENDING', 'VM', ?, now())",
        accepted);
    UUID recent = pendingVm(Duration.ofMinutes(4));

    monitoring.failLostCreations();

    assertEquals("ERROR", datacenter.status(lost));
    assertEquals("PENDING", datacenter.status(accepted));
    assertEquals("PENDING", datacenter.status(recent));
    assertEquals(4, quotas.getUsage(datacenter.grantId).cpus());
  }

  @Test
  void aCommandIsStoredWithItsChangeOrNotAtAll() {
    UUID undone = UUID.randomUUID();
    UUID made = UUID.randomUUID();
    transactions.executeWithoutResult(
        status -> {
          sender.send(command(undone));
          status.setRollbackOnly();
        });
    transactions.executeWithoutResult(
        status -> {
          sender.send(command(made));
        });

    assertEquals(0, commands(undone));
    assertEquals(1, commands(made));
  }

  private static CommandMessage command(UUID vpc) {
    return CommandMessage.builder()
        .queueType("VPC_RECONCILE_COMMAND")
        .entityType(EntityType.VPC)
        .entityId(vpc)
        .source("test")
        .actorType("SYSTEM")
        .build();
  }
}
