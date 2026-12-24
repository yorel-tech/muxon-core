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
package com.yorel.muxon.integration.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.ContentStorageEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ContentStorageRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.content.ContentItemService;
import com.yorel.muxon.services.content.ContentLibraryProviderPathBuilder;
import com.yorel.muxon.services.content.ContentLibraryPublishService;
import com.yorel.muxon.services.content.ContentLibraryService;
import com.yorel.muxon.services.content.ContentStoragePathResolver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Deleting library content queues the removal of its copies on Proxmox storage. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class LibraryCopyCleanupTest extends StorageIntegrationTestBase {

  @TempDir private Path store;

  @Autowired private JdbcTemplate db;
  @Autowired private ContentStorageRepository storages;
  @Autowired private ContentLibraryRepository libraries;
  @Autowired private ContentItemRepository items;
  @Autowired private ContentLibraryService libraryService;
  @Autowired private ContentItemService itemService;
  @Autowired private ContentLibraryPublishService publishService;
  @Autowired private ContentLibraryProviderPathBuilder paths;
  @Autowired private ContentStoragePathResolver resolver;

  private UUID providerId;
  private UUID datacenterId;
  private UUID libraryId;
  private UUID itemId;
  private Path file;

  @BeforeEach
  void setUp() throws Exception {
    providerId = provider("PROXMOX");
    datacenterId = datacenter(providerId);

    ContentStorageEntity storage = new ContentStorageEntity();
    storage.setName("local-" + UUID.randomUUID());
    storage.setStorageType("local");
    storage.setConfig(Map.of("path", store.toString()));
    storage = storages.save(storage);
    ContentLibraryEntity library = new ContentLibraryEntity();
    library.setName("lib-" + UUID.randomUUID());
    library.setLibraryType("local");
    library.setAccessMode("read_write");
    library.setTenantId(ContentLibraryService.SYSTEM_TENANT_ID);
    library.setContentStorageId(storage.getId());
    library.setSyncStatus("synced");
    libraryId = libraries.save(library).getId();
    ContentItemEntity item = new ContentItemEntity();
    item.setLibraryId(libraryId);
    item.setName("ubuntu.iso");
    item.setContentType("iso");
    item.setContentStatus("available");
    item = items.save(item);
    itemId = item.getId();
    paths.applyProviderPaths(item);
    items.save(item);
    file = resolver.artifactRootForStorage(storage).resolve(item.getProviderRelativePath());
    Files.createDirectories(file.getParent());
    Files.writeString(file, "iso");
  }

  @Test
  void deletingALibraryQueuesOneCleanupForEachProvider() {
    distribution(datacenterId, "available");
    distribution(datacenter(providerId), "failed");

    libraryService.delete(libraryId);

    assertEquals(List.of(itemId.toString()), queuedItemIds());
    assertEquals(
        1,
        db.queryForObject(
            "SELECT count(*) FROM jobs WHERE job_type = 'CONTENT_DATACENTER_CLEANUP'"
                + " AND target_entity_type = 'PROVIDER' AND target_entity_id = ?",
            Integer.class,
            providerId));
    assertFalse(libraries.existsById(libraryId));
    assertFalse(Files.exists(file), "the stored file is deleted too");
  }

  @Test
  void deletingAnItemQueuesItsCleanup() {
    distribution(datacenterId, "available");

    itemService.deleteInLibrary(libraryId, itemId);

    assertEquals(List.of(itemId.toString()), queuedItemIds());
  }

  @Test
  void nothingIsQueuedWithoutCopiesOnProxmox() {
    distribution(datacenterId, "pending");
    distribution(datacenter(provider("LIBVIRT")), "available");

    libraryService.delete(libraryId);

    assertEquals(List.of(), queuedItemIds());
  }

  @Test
  void unpublishingKeepsCopiesThatAnotherDatacenterOfTheProviderUses() {
    UUID first = distribution(datacenterId, "available");
    UUID second = distribution(datacenter(providerId), "available");

    publishService.unpublishPlatform(libraryId, first);
    assertEquals(List.of(), queuedItemIds());

    publishService.unpublishPlatform(libraryId, second);
    assertEquals(List.of(itemId.toString()), queuedItemIds());
  }

  @Test
  void anIsoThatIsInADriveIsNotDeleted() {
    UUID distributionId = distribution(datacenterId, "available");
    UUID attached = vm("with-attached-iso");
    db.update(
        "UPDATE vms SET attached_iso_item_ids = ARRAY[?]::uuid[] WHERE id = ?", itemId, attached);
    UUID installed = vm("with-install-iso");
    db.update(
        "UPDATE vms SET install = jsonb_build_object('isoItemId', ?::text) WHERE id = ?",
        itemId.toString(),
        installed);

    for (Runnable delete :
        List.<Runnable>of(
            () -> libraryService.delete(libraryId),
            () -> itemService.delete(itemId),
            () -> publishService.unpublishPlatform(libraryId, distributionId))) {
      IllegalStateException refused = assertThrows(IllegalStateException.class, delete::run);
      assertTrue(refused.getMessage().endsWith("with-attached-iso, with-install-iso"));
    }
    assertEquals(List.of(), queuedItemIds());
    assertTrue(Files.exists(file));

    db.update("UPDATE vms SET status = 'DELETED' WHERE id IN (?, ?)", attached, installed);
    libraryService.delete(libraryId);
    assertEquals(List.of(itemId.toString()), queuedItemIds());
  }

  private List<String> queuedItemIds() {
    return db.queryForList(
        "SELECT jsonb_array_elements_text(payload -> 'itemIds') FROM orchestrator_queue"
            + " WHERE queue_type = 'CONTENT_DATACENTER_CLEANUP_COMMAND' AND entity_id = ?",
        String.class,
        providerId);
  }

  private UUID provider(String type) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint)"
            + " VALUES (?, ?, CAST(? AS provider_type), 'https://pve:8006')",
        id,
        "provider-" + id,
        type);
    return id;
  }

  private UUID datacenter(UUID provider) {
    UUID clusterId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO node_clusters (id, name, provider_id) VALUES (?, ?, ?)",
        clusterId,
        "cluster-" + clusterId,
        provider);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        id,
        "dc-" + id,
        clusterId);
    return id;
  }

  private UUID distribution(UUID datacenter, String status) {
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO content_library_distributions"
            + " (id, library_id, datacenter_id, storage_class_name, replicate_status)"
            + " VALUES (?, ?, ?, 'files', ?)",
        id,
        libraryId,
        datacenter,
        status);
    return id;
  }

  private UUID vm(String name) {
    UUID grantId = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    db.update(
        "INSERT INTO tenant_datacenter_grants (id, tenant_id, datacenter_id) VALUES (?, ?, ?)"
            + " ON CONFLICT DO NOTHING",
        grantId,
        ContentLibraryService.SYSTEM_TENANT_ID,
        datacenterId);
    db.update(
        "INSERT INTO vms (id, name, tenant_datacenter_grant_id, spec, status)"
            + " SELECT ?, ?, g.id, '{}', 'ACTIVE' FROM tenant_datacenter_grants g"
            + " WHERE g.datacenter_id = ?",
        id,
        name,
        datacenterId);
    return id;
  }
}
