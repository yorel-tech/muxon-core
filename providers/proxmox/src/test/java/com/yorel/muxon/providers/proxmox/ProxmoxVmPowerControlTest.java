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
package com.yorel.muxon.providers.proxmox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.db.model.ProviderEntity;
import com.yorel.muxon.db.repository.ProviderRepository;
import com.yorel.muxon.providers.ProviderError;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProxmoxVmPowerControlTest {

  private static final String RUNNING = "{\"status\":\"running\",\"qmpstatus\":\"running\"}";
  private static final String PAUSED = "{\"status\":\"running\",\"qmpstatus\":\"paused\"}";
  private static final String STOPPED = "{\"status\":\"stopped\",\"qmpstatus\":\"stopped\"}";
  private static final String HIBERNATED =
      "{\"status\":\"stopped\",\"qmpstatus\":\"stopped\",\"lock\":\"suspended\"}";
  private static final String VM_PATH = "/api2/json/nodes/pve2/qemu/101/status/";

  private final MockPveServer server = new MockPveServer();

  @AfterEach
  void tearDown() {
    server.close();
  }

  private ProxmoxVmPowerControl power() {
    return power(Duration.ofMinutes(1));
  }

  private ProxmoxVmPowerControl power(Duration stateTimeout) {
    return new ProxmoxVmPowerControl(
        new ProxmoxApiClient(server.baseUrl(), Map.of("apiToken", "t")),
        duration -> {},
        stateTimeout);
  }

  private void stubVm(String... states) {
    server.enqueueGet(
        "/api2/json/cluster/resources",
        """
        [{"type":"qemu","node":"pve1","vmid":100},
         {"type":"lxc","node":"pve1","vmid":102},
         {"type":"qemu","node":"pve2","vmid":101}]
        """);
    for (String state : states) {
      server.enqueueGet(VM_PATH + "current", state);
    }
  }

  private void stubTask(String action, String exitStatus) {
    String upid = "UPID:pve2:0001:" + action + ":101:root@pam:";
    server.enqueue("POST", VM_PATH + action, 200, "{\"data\":\"" + upid + "\"}");
    server.enqueueGet(
        "/api2/json/nodes/pve2/tasks/" + ProxmoxApiClient.encodeSegment(upid) + "/status",
        "{\"status\":\"stopped\",\"exitstatus\":\"" + exitStatus + "\"}");
  }

  /** Power actions sent to Proxmox, in order. */
  private List<String> actions() {
    return server.requests().stream()
        .filter(request -> request.method().equals("POST"))
        .map(request -> request.rawPath().substring(VM_PATH.length()))
        .toList();
  }

  @Test
  void startsStoppedVmOnTheNodeThatHostsIt() {
    stubVm(STOPPED, RUNNING);
    stubTask("start", "OK");

    VmInfo info = power().start(101);

    assertEquals(VmStatus.ACTIVE, info.status());
    assertEquals(VmPowerState.ON, info.powerState());
    assertEquals("pve2", info.metadata().get("node"));
    assertEquals(List.of("start"), actions());
  }

  @Test
  void taskThatEndsWithWarningsSucceeds() {
    stubVm(STOPPED, RUNNING);
    stubTask("start", "WARNINGS: 1");

    assertEquals(VmStatus.ACTIVE, power().start(101).status());
  }

  @Test
  void failedTaskReportsWhatProxmoxSaid() {
    stubVm(STOPPED);
    stubTask("start", "VM is locked (backup)");

    ProxmoxApiException thrown = assertThrows(ProxmoxApiException.class, () -> power().start(101));

    assertTrue(thrown.getMessage().contains("VM is locked (backup)"));
  }

  @Test
  void stopShutsDownCleanlyBeforeForcing() {
    stubVm(RUNNING, STOPPED);
    stubTask("shutdown", "OK");

    VmInfo info = power().stop(101);

    assertEquals(VmStatus.STOPPED, info.status());
    String body = server.lastRequest("POST", VM_PATH + "shutdown").body();
    assertTrue(body.contains("forceStop=1"));
    assertTrue(body.contains("timeout=60"));
  }

  @Test
  void statesThatAlreadyHoldNeedNoTask() {
    stubVm(RUNNING, RUNNING);
    assertEquals(VmStatus.ACTIVE, power().start(101).status());
    stubVm(STOPPED);
    assertEquals(VmStatus.STOPPED, power().stop(101).status());
    stubVm(HIBERNATED);
    assertEquals(VmStatus.SUSPENDED, power().suspend(101).status());
    stubVm(RUNNING, RUNNING);
    assertEquals(VmStatus.ACTIVE, power().resume(101).status());

    assertEquals(List.of(), actions());
  }

  @Test
  void restartWaitsUntilTheVmIsBackUp() {
    // The reboot task ends while the VM is still down.
    stubVm(RUNNING, RUNNING, STOPPED, STOPPED, RUNNING);
    stubTask("reboot", "OK");

    assertEquals(VmStatus.ACTIVE, power().restart(101).status());
    assertEquals(List.of("reboot"), actions());
    assertEquals(5, server.countRequests("GET", VM_PATH + "current"));
  }

  @Test
  void restartResetsGuestThatDoesNotShutDown() {
    stubVm(RUNNING, RUNNING, RUNNING, RUNNING);
    stubTask("reboot", "VM quit/powerdown failed - got timeout");
    stubTask("reset", "OK");

    assertEquals(VmStatus.ACTIVE, power().restart(101).status());
    assertEquals(List.of("reboot", "reset"), actions());
  }

  @Test
  void restartStartsStoppedVm() {
    stubVm(STOPPED, RUNNING);
    stubTask("start", "OK");

    assertEquals(VmStatus.ACTIVE, power().restart(101).status());
    assertEquals(List.of("start"), actions());
  }

  @Test
  void suspendSavesMemoryToDisk() {
    stubVm(RUNNING, HIBERNATED);
    stubTask("suspend", "OK");

    VmInfo info = power().suspend(101);

    assertEquals(VmStatus.SUSPENDED, info.status());
    assertEquals(VmPowerState.SUSPENDED, info.powerState());
    assertEquals("todisk=1", server.lastRequest("POST", VM_PATH + "suspend").body());
  }

  @Test
  void suspendRejectsStoppedVm() {
    stubVm(STOPPED);

    assertThrows(IllegalStateException.class, () -> power().suspend(101));
    assertEquals(List.of(), actions());
  }

  @Test
  void resumesFromDiskAndFromPause() {
    stubVm(HIBERNATED, RUNNING);
    stubTask("resume", "OK");
    assertEquals(VmStatus.ACTIVE, power().resume(101).status());

    stubVm(PAUSED, RUNNING);
    stubTask("resume", "OK");
    assertEquals(VmStatus.ACTIVE, power().resume(101).status());

    assertEquals(List.of("resume", "resume"), actions());
  }

  @Test
  void resumeRejectsVmThatIsNotSuspended() {
    stubVm(STOPPED);

    assertThrows(IllegalStateException.class, () -> power().resume(101));
    assertEquals(List.of(), actions());
  }

  @Test
  void vmThatNeverReachesTheStateTimesOut() {
    stubVm(STOPPED, STOPPED);
    stubTask("start", "OK");

    ProxmoxApiException thrown =
        assertThrows(ProxmoxApiException.class, () -> power(Duration.ofNanos(1)).start(101));

    assertEquals(ProxmoxApiException.Kind.TIMEOUT, thrown.kind());
  }

  @Test
  void ticketLoginDefaultsTheRealm() {
    assertEquals("pam", ProxmoxVmPowerControl.withRealm(Map.of("username", "root")).get("realm"));
    assertEquals(
        "pve",
        ProxmoxVmPowerControl.withRealm(Map.of("username", "ops", "realm", "pve")).get("realm"));
    assertFalse(
        ProxmoxVmPowerControl.withRealm(Map.of("username", "root@pam", "realm", "pam"))
            .containsKey("realm"));
  }

  // ── Through the provider ──────────────────────────────────────────────────

  private ProxmoxVmProvider provider() {
    ProviderEntity entity = new ProviderEntity();
    entity.setEndpoint(server.baseUrl());
    entity.setCredentials(Map.of("apiToken", "t"));
    ProviderRepository repository =
        (ProviderRepository)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {ProviderRepository.class},
                (proxy, method, args) -> Optional.of(entity));
    return new ProxmoxVmProvider(UUID.randomUUID(), repository, null, null);
  }

  private static VmOperationRequest request(String externalId) {
    return VmOperationRequest.builder().vmId(UUID.randomUUID()).externalVmId(externalId).build();
  }

  @Test
  void providerRunsPowerOperations() {
    stubVm(STOPPED, RUNNING);
    stubTask("start", "OK");

    VmOperationResult result = provider().startVm(request("101")).join();

    assertEquals(VmOperationResult.ResultType.SUCCESS, result.resultType());
    assertEquals("101", result.vmInfo().externalVmId());
  }

  @Test
  void providerFailuresCarryMessageAndType() {
    stubVm();
    VmOperationResult missing = provider().stopVm(request("999")).join();
    assertEquals(VmOperationResult.ResultType.NOT_FOUND, missing.resultType());
    assertTrue(missing.message().contains("999"));

    server.enqueue("GET", "/api2/json/cluster/resources", 403, "{}");
    VmOperationResult forbidden = provider().restartVm(request("101")).join();
    assertEquals(VmOperationResult.ResultType.FAILED, forbidden.resultType());
    assertEquals(ProviderError.ErrorCode.AUTHENTICATION_ERROR, forbidden.error().code());

    VmOperationResult unprovisioned = provider().suspendVm(request(null)).join();
    assertEquals(VmOperationResult.ResultType.FAILED, unprovisioned.resultType());
  }

  @Test
  void aRepeatedRestartDoesNotRebootAgain() {
    SavedCheckpoint saved = new SavedCheckpoint(Map.of());
    stubVm(RUNNING, RUNNING, RUNNING);
    stubTask("reboot", "OK");
    saved.run(() -> power().restart(101));

    stubVm(RUNNING, RUNNING, RUNNING);
    String task =
        "/api2/json/nodes/pve2/tasks/"
            + ProxmoxApiClient.encodeSegment("UPID:pve2:0001:reboot:101:root@pam:")
            + "/status";
    server.enqueueGet(task, "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");
    server.enqueueGet(task, "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}");
    saved.run(() -> power().restart(101));

    assertEquals(List.of("reboot"), actions());
  }
}
