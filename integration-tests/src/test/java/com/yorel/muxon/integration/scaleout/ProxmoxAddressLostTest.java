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
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.scale.FakePveCluster;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** The Proxmox node whose address Muxon uses goes away, and the cluster lives on. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class ProxmoxAddressLostTest extends StorageIntegrationTestBase {

  @Autowired private ApplicationContext core;
  @Autowired private JdbcTemplate db;

  private final FakePveCluster proxmox = new FakePveCluster(Duration.ofSeconds(1));
  private SimulatedDatacenter datacenter;

  @BeforeEach
  void setUp() {
    db.update("DELETE FROM orchestrator_queue");
    db.update("DELETE FROM work_claims");
    datacenter = new SimulatedDatacenter(core, proxmox);
    datacenter.addAddress(core, proxmox, proxmox.openAnotherAddress());
  }

  @AfterEach
  void stop() {
    proxmox.close();
  }

  @Test
  void vmsAreCreatedThroughTheOtherAddress() {
    try (var worker = new OrchestratorProcess(core.getEnvironment()).awaitStart()) {
      List<UUID> before = request("before", 12);
      Waiting.until(
          "some VMs to exist",
          Duration.ofMinutes(2),
          () -> proxmox.vmNames().size() >= 4,
          worker::log);

      proxmox.closeFirstAddress();
      List<UUID> after = request("after", 6);

      List<UUID> all = Stream.concat(before.stream(), after.stream()).toList();
      datacenter.awaitStatus(all, "ACTIVE", Duration.ofMinutes(3), worker::log);
      assertEquals(18, new HashSet<>(proxmox.vmNames()).size());
      assertEquals(18, proxmox.vmNames().size());
    }
  }

  private List<UUID> request(String name, int count) {
    return IntStream.range(0, count).mapToObj(i -> datacenter.requestVm(name + "-" + i)).toList();
  }
}
