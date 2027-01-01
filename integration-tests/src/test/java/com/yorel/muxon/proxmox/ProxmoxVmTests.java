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
package com.yorel.muxon.proxmox;

import static com.yorel.muxon.tests.util.AccessTestUtil.as;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.ProviderType;
import com.yorel.muxon.tests.BaseIntegrationTest;
import com.yorel.muxon.tests.util.ProviderTestUtil;
import com.yorel.muxon.tests.util.VmTestUtil;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Creates VMs through the Muxon API on a real Proxmox server and checks the result on that server.
 * Run with {@code ./gradlew :integration-tests:proxmoxTest}.
 */
@Tag("proxmox")
public class ProxmoxVmTests extends BaseIntegrationTest {

  private static final long GIB = 1024L * 1024 * 1024;
  private static final Duration JOB_TIMEOUT = Duration.ofMinutes(5);

  private static ProxmoxServer proxmox;
  private static String tenantId;
  private static String providerId;
  private static String datacenterId;
  private static String grantId;
  private static String storageClass;

  private final List<String> createdVms = new ArrayList<>();
  private String libraryPath;

  @BeforeAll
  public static void connectProxmox() {
    proxmox = ProxmoxServer.fromEnvironment();
    signIn();
    tenantId = as(accessToken).get("/tenants").jsonPath().getString("items[0].id");
    signIn();

    Response provider =
        ProviderTestUtil.createProvider(
            ProviderTestUtil.generateUniqueProviderName(),
            ProviderType.PROXMOX,
            proxmox.endpoint(),
            proxmox.credentials());
    assertStatusCode(provider, 201);
    providerId = provider.jsonPath().getString("id");

    Response sync = as(accessToken).post("/providers/{id}/sync", providerId);
    assertStatusCode(sync, 202);
    waitForTask(sync.jsonPath().getString("taskId"));

    // Matches only directory storage, which is where Proxmox takes image uploads.
    storageClass = "its-" + UUID.randomUUID().toString().substring(0, 8);
    Map<String, Object> capabilities =
        Map.of("performance", "low", "media", "hdd", "shared", false, "redundancy", "none");
    assertStatusCode(
        as(accessToken)
            .body(Map.of("name", storageClass, "capabilities", capabilities))
            .post("/storage-classes"),
        201);

    Response clusters = as(accessToken).get("/providers/{id}/node-clusters", providerId);
    assertStatusCode(clusters, 200);
    Response datacenter =
        as(accessToken)
            .body(
                Map.of(
                    "name", ProviderTestUtil.generateUniqueDatacenterName(),
                    "nodeClusterId", clusters.jsonPath().getString("items[0].id"),
                    "capacity",
                        Map.of("totalCpus", 100, "totalMemoryGb", 100, "totalStorageGb", 1000),
                    "settings", Map.of("storageClasses", List.of(storageClass))))
            .post("/datacenters");
    assertStatusCode(datacenter, 201);
    datacenterId = datacenter.jsonPath().getString("id");

    Response grant = ProviderTestUtil.createTenantDatacenterGrant(tenantId, datacenterId);
    assertStatusCode(grant, 201);
    grantId = grant.jsonPath().getString("id");
  }

  /** Tokens last a few minutes, less than these tests may take. */
  private static void signIn() {
    accessToken = getAccessToken();
    ProviderTestUtil.setup(environment, accessToken);
    VmTestUtil.setup(environment, accessToken, tenantId);
  }

  @AfterEach
  public void removeWhatIsLeft() {
    signIn();
    for (String vmId : List.copyOf(createdVms)) {
      deleteVm(vmId);
    }
    if (libraryPath != null) {
      as(accessToken).delete(libraryPath);
    }
  }

  @AfterAll
  public static void disconnectProxmox() {
    if (datacenterId != null) {
      signIn();
      assertStatusCode(ProviderTestUtil.deleteTenantDatacenterGrant(tenantId, datacenterId), 204);
      assertStatusCode(ProviderTestUtil.deleteDatacenter(datacenterId), 204);
      assertStatusCode(ProviderTestUtil.deleteProvider(providerId), 204);
    }
  }

  @Test
  public void vmWithOneDisk() {
    CreatedVm vm = createVm(null, 1);

    JsonNode config = proxmox.config(vm.node(), vm.vmid());
    assertEquals(1, config.path("cores").asInt());
    assertEquals(512, config.path("memory").asInt());
    assertDisks(vm, 1);
  }

  @Test
  public void vmWithSeveralDisksFromCreateToDelete() {
    CreatedVm vm = createVm(null, 1, 3, 2);
    assertDisks(vm, 1, 3, 2);
    assertTrue(
        proxmox.config(vm.node(), vm.vmid()).path("boot").asString("").startsWith("order=scsi0"),
        "The VM starts from its first disk");

    assertAccepted(VmTestUtil.stopVm(vm.id()));
    waitFor("VM stopped", () -> "stopped".equals(proxmox.power(vm.node(), vm.vmid())));
    waitForStatus(vm.id(), "STOPPED");
    assertAccepted(VmTestUtil.startVm(vm.id()));
    waitFor("VM running", () -> "running".equals(proxmox.power(vm.node(), vm.vmid())));
    waitForStatus(vm.id(), "ACTIVE");
    assertDisks(vm, 1, 3, 2);

    deleteVm(vm.id());
    assertNull(proxmox.nodeOf(vm.vmid()), "The VM is gone from Proxmox");
    assertEquals(Map.of(), proxmox.volumes(vm.node(), vm.vmid()), "Its disks are gone too");
  }

  @Test
  public void diskAddedToAndRemovedFromARunningVm() {
    CreatedVm vm = createVm(null, 1);
    String vmPath = "/tenants/" + tenantId + "/vms/" + vm.id();

    Response added = as(accessToken).body(Map.of("sizeMb", 2048)).post(vmPath + "/disks");

    assertAccepted(added);
    waitFor("disk added", () -> proxmox.config(vm.node(), vm.vmid()).has("scsi1"));
    waitFor("change recorded", () -> !hasUnfinishedChange(vm.id()));
    assertDisks(vm, 1, 2);

    assertStatusCode(as(accessToken).delete(vmPath + "/disks/1"), 202);
    waitFor("disk removed", () -> !proxmox.config(vm.node(), vm.vmid()).has("scsi1"));
    waitFor("change recorded", () -> !hasUnfinishedChange(vm.id()));
    assertDisks(vm, 1);
  }

  private static boolean hasUnfinishedChange(String vmId) {
    Response vm = VmTestUtil.getVm(vmId);
    return vm.jsonPath().getList("spec.storage.disks.state").stream().anyMatch(s -> s != null)
        || vm.jsonPath().get("current_task") != null;
  }

  @Test
  public void diskGoesOnTheStorageNamedForItsClass() {
    String storage = "its-" + UUID.randomUUID().toString().substring(0, 8);
    proxmox.addDiskStorage(storage);
    try {
      setOverrides(
          List.of(Map.of("providerType", "PROXMOX", "providerStorageNames", List.of(storage))));

      CreatedVm vm =
          createVm(
              null,
              List.of(
                  Map.of("sizeMb", 1024, "storageClass", storageClass), Map.of("sizeMb", 2048)));

      JsonNode config = proxmox.config(vm.node(), vm.vmid());
      String classed = config.path("scsi0").asString("").split(",")[0];
      String unclassed = config.path("scsi1").asString("").split(",")[0];
      assertEquals(
          GIB, proxmox.volumes(vm.node(), vm.vmid(), storage).get(classed), "scsi0 is " + classed);
      assertEquals(2 * GIB, proxmox.volumes(vm.node(), vm.vmid()).get(unclassed));

      deleteVm(vm.id());
      assertEquals(Map.of(), proxmox.volumes(vm.node(), vm.vmid(), storage));
    } finally {
      // The disks have to be gone before the storage that holds them.
      for (String vmId : List.copyOf(createdVms)) {
        deleteVm(vmId);
      }
      setOverrides(List.of());
      proxmox.removeStorage(storage);
    }
  }

  private static void setOverrides(List<Map<String, Object>> overrides) {
    signIn();
    assertStatusCode(
        as(accessToken)
            .body(Map.of("storageClassName", storageClass, "overrides", overrides))
            .put("/storage-classes/{name}/storage-overrides", storageClass),
        200);
  }

  @Test
  public void vmFromTemplateGetsEveryTemplateDiskAndTheExtraOne() throws Exception {
    String templateId = publishTemplate(1, 2);

    // The first disk grows, the second keeps the template's size and the third is new.
    CreatedVm vm = createVm(templateId, 3, 2, 1);

    assertDisks(vm, 3, 2, 1);
  }

  @Test
  public void adoptReleaseAndDeleteAVmThatMuxonDidNotCreate() {
    String name = VmTestUtil.generateUniqueVmName();
    String vmid = proxmox.createVm(name);
    String node = proxmox.nodeOf(vmid);
    JsonNode before = proxmox.config(node, vmid);
    String unmanaged = "items.findAll { it.externalId == '" + vmid + "' }.name";
    // Proxmox gives the ID of a deleted VM away again, and lists the old name for some seconds.
    waitFor(
        "new VM listed", () -> List.of(name).equals(adoption("unmanaged-vms").getList(unmanaged)));

    String released = adopt(vmid);
    assertEquals(List.of(), adoption("unmanaged-vms").getList(unmanaged));
    assertStatusCode(
        as(accessToken).delete("/datacenters/{id}/adopted-vms/{vm}", datacenterId, released), 204);
    createdVms.remove(released);
    assertEquals(before, proxmox.config(node, vmid), "Proxmox still has the VM, unchanged");

    CreatedVm vm = new CreatedVm(adopt(vmid), vmid, node);
    waitForStatus(vm.id(), "STOPPED");
    assertAccepted(VmTestUtil.startVm(vm.id()));
    waitFor("VM running", () -> "running".equals(proxmox.power(node, vmid)));
    waitForStatus(vm.id(), "ACTIVE");
    deleteVm(vm.id());
    assertNull(proxmox.nodeOf(vmid), "Deleting an adopted VM deletes it from Proxmox");
    assertEquals(Map.of(), proxmox.volumes(node, vmid));
  }

  private static JsonPath adoption(String list) {
    Response response = as(accessToken).get("/datacenters/{id}/" + list, datacenterId);
    assertStatusCode(response, 200);
    return response.jsonPath();
  }

  private String adopt(String vmid) {
    Response adopted =
        as(accessToken)
            .body(Map.of("externalId", vmid, "tenantDatacenterGrantId", grantId))
            .post("/datacenters/{id}/adopted-vms", datacenterId);
    assertStatusCode(adopted, 201);
    String id = adopted.jsonPath().getString("id");
    createdVms.add(id);
    return id;
  }

  @Test
  public void resizeSnapshotAndRevert() {
    CreatedVm vm = createVm(null, 1);
    assertAccepted(VmTestUtil.stopVm(vm.id()));
    waitForStatus(vm.id(), "STOPPED");
    waitUntilIdle(vm.id());

    String path = "/tenants/" + tenantId + "/vms/" + vm.id();
    assertAccepted(as(accessToken).body(Map.of("name", "before-resize")).post(path + "/snapshots"));
    waitFor("Snapshot available", () -> "AVAILABLE".equals(snapshotStatus(path)));
    waitUntilIdle(vm.id());

    assertAccepted(
        as(accessToken)
            .body(
                Map.of(
                    "cpus",
                    2,
                    "memorySizeMb",
                    768,
                    "disks",
                    List.of(Map.of("slot", 0, "sizeMb", 2048))))
            .post(path + "/resize"));
    waitFor(
        "VM resized", () -> VmTestUtil.getVm(vm.id()).jsonPath().getInt("spec.compute.cpus") == 2);
    JsonNode config = proxmox.config(vm.node(), vm.vmid());
    assertEquals(2, config.path("cores").asInt());
    assertEquals(768, config.path("memory").asInt());
    assertDisks(vm, 2);
    waitUntilIdle(vm.id());

    String snapshotId =
        as(accessToken).get(path + "/snapshots").jsonPath().getString("items[0].id");
    assertAccepted(as(accessToken).post(path + "/snapshots/" + snapshotId + "/revert"));
    waitFor(
        "VM reverted", () -> VmTestUtil.getVm(vm.id()).jsonPath().getInt("spec.compute.cpus") == 1);
    assertEquals(512, proxmox.config(vm.node(), vm.vmid()).path("memory").asInt());
    assertDisks(vm, 1);
    waitUntilIdle(vm.id());

    assertAccepted(as(accessToken).delete(path + "/snapshots/" + snapshotId));
    waitFor("Snapshot deleted", () -> snapshotStatus(path) == null);
    waitUntilIdle(vm.id());
  }

  private static String snapshotStatus(String vmPath) {
    return as(accessToken).get(vmPath + "/snapshots").jsonPath().getString("items[0].status");
  }

  private record CreatedVm(String id, String vmid, String node) {}

  /** Creates a VM with disks of these sizes and waits until it runs. */
  private CreatedVm createVm(String templateId, int... diskSizesGib) {
    return createVm(
        templateId,
        Arrays.stream(diskSizesGib)
            .mapToObj(gib -> Map.<String, Object>of("sizeMb", gib * 1024))
            .toList());
  }

  private CreatedVm createVm(String templateId, List<Map<String, Object>> disks) {
    Map<String, Object> request = new HashMap<>();
    request.put("name", VmTestUtil.generateUniqueVmName());
    request.put("tenant_datacenter_grant_id", grantId);
    request.put(
        "spec",
        Map.of(
            "compute", Map.of("cpus", 1, "memorySizeMb", 512), "storage", Map.of("disks", disks)));
    if (templateId != null) {
      request.put("content_item_id", templateId);
    }
    Response created = as(accessToken).body(request).post("/tenants/{id}/vms", tenantId);
    assertStatusCode(created, 202);
    String id = created.jsonPath().getString("id");
    createdVms.add(id);

    waitForStatus(id, "ACTIVE");
    // The VM is ACTIVE a moment before its create job ends, and takes no change until then.
    waitFor(
        "VM " + id + " has no job left",
        () -> VmTestUtil.getVm(id).jsonPath().get("current_task") == null);
    String vmid = VmTestUtil.getVm(id).jsonPath().getString("external_id");
    assertNotNull(vmid, "Muxon knows the VM's Proxmox ID");
    String node = proxmox.nodeOf(vmid);
    assertNotNull(node, "Proxmox has VM " + vmid);
    assertEquals("running", proxmox.power(node, vmid));
    return new CreatedVm(id, vmid, node);
  }

  /** The VM has exactly these disks on Proxmox, in this order, and no other volume. */
  private static void assertDisks(CreatedVm vm, int... sizesGib) {
    JsonNode config = proxmox.config(vm.node(), vm.vmid());
    Map<String, Long> volumes = proxmox.volumes(vm.node(), vm.vmid());
    List<Long> actual = new ArrayList<>();
    for (int i = 0; config.has("scsi" + i); i++) {
      String volumeId = config.path("scsi" + i).asString("").split(",")[0];
      Long size = volumes.get(volumeId);
      assertNotNull(size, "scsi" + i + " is " + volumeId + ", which is not in " + volumes);
      actual.add(size / GIB);
      assertEquals(0, size % GIB, volumeId + " has " + size + " bytes");
    }
    assertEquals(Arrays.stream(sizesGib).mapToObj(Long::valueOf).toList(), actual);
    assertEquals(sizesGib.length, volumes.size(), "Volumes of the VM: " + volumes);
    assertFalse(config.has("unused0"), "No disk is left unattached");
  }

  private void deleteVm(String vmId) {
    assertAccepted(VmTestUtil.deleteVm(vmId));
    waitFor(
        "VM " + vmId + " deleted",
        () -> {
          Response vm = VmTestUtil.getVm(vmId);
          return vm.statusCode() == 404 || "DELETED".equals(vm.jsonPath().getString("status"));
        });
    createdVms.remove(vmId);
  }

  /** Puts a template with one image per size in a library and copies it to Proxmox. */
  private String publishTemplate(int... diskSizesGib) throws Exception {
    Response library =
        as(accessToken)
            .body(Map.of("name", "its-" + UUID.randomUUID(), "type", "local"))
            .post("/tenants/{id}/content-libraries", tenantId);
    assertStatusCode(library, 201);
    libraryPath =
        "/tenants/" + tenantId + "/content-libraries/" + library.jsonPath().getString("id");

    List<Map<String, Object>> disks = new ArrayList<>();
    for (int i = 0; i < diskSizesGib.length; i++) {
      disks.add(
          Map.of(
              "id",
              "disk-" + i,
              "format",
              "qcow2",
              "bus",
              "scsi",
              "bootOrder",
              i + 1,
              "sizeBytes",
              diskSizesGib[i] * GIB,
              "readonly",
              false));
    }
    Map<String, Object> spec =
        Map.of(
            "firmware", "bios",
            "compute", Map.of("cpuCores", 1, "memoryMB", 512),
            "disks", disks,
            "network", List.of(Map.of("id", "nic-0", "model", "virtio")),
            "customization", Map.of("type", "none", "osFamily", "linux"));
    Response item =
        as(accessToken)
            .body(
                Map.of(
                    "name",
                    "two-disks",
                    "contentType",
                    "vm_template",
                    "templateSpec",
                    Map.of(
                        "apiVersion",
                        "muxon.io/v1",
                        "kind",
                        "VmTemplate",
                        "metadata",
                        Map.of("name", "two-disks"),
                        "spec",
                        spec)))
            .post(libraryPath + "/items");
    assertStatusCode(item, 201);
    String itemId = item.jsonPath().getString("id");
    for (int size : diskSizesGib) {
      upload(libraryPath + "/items/" + itemId + "/uploads", EmptyQcow2.ofSize(size * GIB));
    }

    Response published =
        as(accessToken)
            .body(Map.of("datacenterId", datacenterId, "storageClassName", storageClass))
            .post(libraryPath + "/publish");
    assertStatusCode(published, 201);
    String distributions = libraryPath + "/distributions";
    String distributionId = published.jsonPath().getString("id");
    assertAccepted(as(accessToken).post(distributions + "/" + distributionId + "/replicate"));
    waitFor(
        "Template copied to Proxmox",
        () -> {
          Response response = as(accessToken).get(distributions);
          assertStatusCode(response, 200);
          JsonPath state = response.jsonPath();
          String entry = "items.find { it.id == '" + distributionId + "' }.";
          String status = state.getString(entry + "replicateStatus");
          assertFalse(
              "failed".equals(status),
              () -> "Copy failed: " + state.getString(entry + "errorMessage"));
          return "available".equals(status);
        });
    return itemId;
  }

  private static void upload(String path, byte[] content) throws Exception {
    String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    Response session =
        as(accessToken)
            .body(
                Map.of(
                    "totalSize",
                    content.length,
                    "checksumAlgorithm",
                    "sha256",
                    "expectedChecksum",
                    sha256))
            .post(path);
    assertStatusCode(session, 201);
    String upload = path + "/" + session.jsonPath().getString("id");
    assertStatusCode(
        as(accessToken)
            .contentType("application/octet-stream")
            .header("Content-Range", "bytes 0-" + (content.length - 1) + "/" + content.length)
            .body(content)
            .put(upload),
        200);
    assertStatusCode(as(accessToken).post(upload + "/complete"), 204);
  }

  private static void assertAccepted(Response response) {
    assertEquals(2, response.statusCode() / 100, () -> response.getBody().asString());
  }

  private static void waitForStatus(String vmId, String status) {
    waitFor(
        "VM " + vmId + " " + status,
        () -> {
          String current = VmTestUtil.getVm(vmId).jsonPath().getString("status");
          assertFalse("ERROR".equals(current), () -> "VM failed. Its jobs: " + jobErrors());
          return status.equals(current);
        });
  }

  /**
   * A VM shows its new state before the job that changed it has ended, and takes no other change
   * until then.
   */
  private static void waitUntilIdle(String vmId) {
    waitFor(
        "VM " + vmId + " idle",
        () -> VmTestUtil.getVm(vmId).jsonPath().get("current_task") == null);
  }

  private static String jobErrors() {
    return environment.sql(
        "SELECT string_agg(error_message, '; ') FROM jobs WHERE error_message IS NOT NULL");
  }

  private static void waitForTask(String taskId) {
    waitFor(
        "Task " + taskId,
        () -> {
          JsonPath task = as(accessToken).get("/tasks/{id}", taskId).jsonPath();
          String status = task.getString("status");
          assertFalse(
              "FAILED".equals(status), () -> "Task failed: " + task.getString("errorMessage"));
          return "COMPLETED".equals(status);
        });
  }

  /** Checks every two seconds. A failed assertion in the condition ends the wait at once. */
  private static void waitFor(String what, Supplier<Boolean> condition) {
    Instant deadline = Instant.now().plus(JOB_TIMEOUT);
    Instant nextSignIn = Instant.now();
    while (true) {
      if (!Instant.now().isBefore(nextSignIn)) {
        signIn();
        nextSignIn = Instant.now().plusSeconds(60);
      }
      if (condition.get()) {
        return;
      }
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError(what + ": not done after " + JOB_TIMEOUT.toMinutes() + " minutes");
      }
      try {
        Thread.sleep(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }
}
