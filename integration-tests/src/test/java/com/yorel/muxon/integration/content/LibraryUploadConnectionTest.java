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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.enums.JobStatus;
import com.yorel.muxon.api.model.ContentItemUploadInitiate;
import com.yorel.muxon.auth.UserPrincipal;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.ContentStorageEntity;
import com.yorel.muxon.db.model.JobEntity;
import com.yorel.muxon.db.model.ProviderStorageEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ContentStorageRepository;
import com.yorel.muxon.db.repository.JobRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.content.ContentItemUploadService;
import com.yorel.muxon.services.content.ContentLibraryProviderPathBuilder;
import com.yorel.muxon.services.content.ContentLibraryService;
import com.yorel.muxon.services.content.ContentStoragePathResolver;
import com.yorel.muxon.services.content.ContentStorageS3Uploader;
import com.yorel.muxon.services.content.LibraryFileCopier;
import com.yorel.muxon.services.storage.scheduler.StorageSchedulerService;
import com.yorel.muxon.services.task.TaskOrchestrationService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** No database connection may be in use while the bytes of a library file are being moved. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    // Scheduled jobs would use connections of their own during the measurement.
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class LibraryUploadConnectionTest extends StorageIntegrationTestBase {

  private static final byte[] FILE = "disk image".getBytes();

  @Autowired private WebApplicationContext context;
  @Autowired private HikariDataSource dataSource;
  @Autowired private JdbcTemplate db;
  @Autowired private ContentStorageRepository storages;
  @Autowired private ContentLibraryRepository libraries;
  @Autowired private ContentItemRepository items;
  @Autowired private ContentItemUploadService uploads;
  @Autowired private JobRepository jobs;
  @Autowired private TaskOrchestrationService tasks;
  @Autowired private ContentLibraryProviderPathBuilder paths;
  @Autowired private ContentStoragePathResolver resolver;
  @MockitoBean private ContentStorageS3Uploader s3;
  @MockitoBean private StorageSchedulerService scheduler;
  @MockitoSpyBean private LibraryFileCopier copier;

  private final List<Integer> connectionsInUse = new ArrayList<>();
  private MockMvc mvc;
  private UUID libraryId;
  private UUID itemId;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(context).build();
    signInAsSystemAdmin();
    when(s3.isS3(any())).thenReturn(true);

    ContentStorageEntity storage = new ContentStorageEntity();
    storage.setName("s3-" + UUID.randomUUID());
    storage.setStorageType("s3");
    storage.setConfig(Map.of("bucket", "images"));
    libraryId = library(storages.save(storage).getId());
    itemId = item(libraryId);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void noConnectionIsUsedWhileAChunkIsReceived() throws Exception {
    UUID uploadId = initiate();

    mvc.perform(
            put(uploadPath(uploadId))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Range", "bytes 0-" + (FILE.length - 1) + "/" + FILE.length)
                .with(MeasuredBody::new))
        .andExpect(status().is2xxSuccessful());

    assertNoConnectionInUse();
  }

  @Test
  void noConnectionIsUsedWhileAFinishedUploadIsStored() throws Exception {
    UUID uploadId = initiate();
    uploads.putChunkPlatform(
        libraryId,
        itemId,
        uploadId,
        "bytes 0-" + (FILE.length - 1) + "/" + FILE.length,
        new org.springframework.core.io.ByteArrayResource(FILE));
    doAnswer(call -> measure()).when(s3).uploadObject(any(), any(), anyString());

    mvc.perform(post(uploadPath(uploadId) + "/complete")).andExpect(status().is2xxSuccessful());

    assertNoConnectionInUse();
    assertEquals("available", items.findById(itemId).orElseThrow().getContentStatus());
  }

  @Test
  void noConnectionIsUsedWhileALibraryIsCopiedToAPool(@TempDir Path store, @TempDir Path pool)
      throws Exception {
    UUID distributionId = libraryOnDisk(store, pool);
    doAnswer(
            call -> {
              measure();
              // What the heartbeat timer does every minute.
              CompletableFuture.runAsync(() -> tasks.heartbeat(job().getId())).join();
              return call.callRealMethod();
            })
        .when(copier)
        .copy(any(), any());

    mvc.perform(post(replicatePath(distributionId))).andExpect(status().is2xxSuccessful());

    assertNoConnectionInUse();
    try (Stream<Path> copied = Files.walk(pool)) {
      assertEquals(1, copied.filter(Files::isRegularFile).count());
    }
    assertEquals(JobStatus.COMPLETED, job().getStatus());
    assertEquals("available", replicateStatus(distributionId));
  }

  @Test
  void aFailedCopyIsRecorded(@TempDir Path store, @TempDir Path pool) throws Exception {
    UUID distributionId = libraryOnDisk(store, pool);
    doThrow(new IOException("disk full")).when(copier).copy(any(), any());

    mvc.perform(post(replicatePath(distributionId))).andExpect(status().isConflict());

    assertEquals(JobStatus.FAILED, job().getStatus());
    assertEquals("failed", replicateStatus(distributionId));
  }

  @Test
  void aCopyCancelledMidwayStaysCancelled(@TempDir Path store, @TempDir Path pool)
      throws Exception {
    UUID distributionId = libraryOnDisk(store, pool);
    doAnswer(
            call -> {
              db.update(
                  "UPDATE jobs SET status = 'CANCELLED', cancellation_requested = true WHERE id = ?",
                  job().getId());
              return call.callRealMethod();
            })
        .when(copier)
        .copy(any(), any());

    mvc.perform(post(replicatePath(distributionId)));

    assertEquals(JobStatus.CANCELLED, job().getStatus());
    assertEquals("failed", replicateStatus(distributionId));
  }

  /** A library with one stored file, published to a datacenter whose pool is a directory. */
  private UUID libraryOnDisk(Path store, Path pool) throws Exception {
    when(s3.isS3(any())).thenReturn(false);
    ContentStorageEntity storage = new ContentStorageEntity();
    storage.setName("local-" + UUID.randomUUID());
    storage.setStorageType("local");
    storage.setConfig(Map.of("path", store.toString()));
    libraryId = library(storages.save(storage).getId());
    itemId = item(libraryId);
    ContentItemEntity item = items.findById(itemId).orElseThrow();
    item.setContentStatus("available");
    paths.applyProviderPaths(item);
    items.save(item);
    Path file = resolver.artifactRootForStorage(storage).resolve(item.getProviderRelativePath());
    Files.createDirectories(file.getParent());
    Files.write(file, FILE);

    UUID providerId = UUID.randomUUID();
    UUID clusterId = UUID.randomUUID();
    UUID datacenterId = UUID.randomUUID();
    UUID distributionId = UUID.randomUUID();
    db.update(
        "INSERT INTO providers (id, name, type, endpoint) VALUES (?, 'kvm', 'LIBVIRT', 'qemu:///')",
        providerId);
    db.update(
        "INSERT INTO node_clusters (id, name, provider_id) VALUES (?, 'c', ?)",
        clusterId,
        providerId);
    db.update(
        "INSERT INTO datacenters (id, name, node_cluster_id) VALUES (?, ?, ?)",
        datacenterId,
        "dc-" + datacenterId,
        clusterId);
    db.update(
        "INSERT INTO content_library_distributions"
            + " (id, library_id, datacenter_id, storage_class_name) VALUES (?, ?, ?, 'files')",
        distributionId,
        libraryId,
        datacenterId);
    ProviderStorageEntity target = new ProviderStorageEntity();
    target.setCapabilities(Map.of("host_path", pool.toString()));
    when(scheduler.findMatchingStoragePoolsForProvider("files", providerId))
        .thenReturn(List.of(target));
    return distributionId;
  }

  private String replicatePath(UUID distributionId) {
    return "/api/v1/platform/content-libraries/%s/distributions/%s/replicate"
        .formatted(libraryId, distributionId);
  }

  private JobEntity job() {
    return jobs.findAll().stream()
        .filter(job -> libraryId.equals(job.getTargetEntityId()))
        .findFirst()
        .orElseThrow();
  }

  private String replicateStatus(UUID distributionId) {
    return db.queryForObject(
        "SELECT replicate_status FROM content_library_distributions WHERE id = ?",
        String.class,
        distributionId);
  }

  private void assertNoConnectionInUse() {
    assertEquals(List.of(0), connectionsInUse.stream().distinct().toList());
  }

  private Object measure() {
    connectionsInUse.add(dataSource.getHikariPoolMXBean().getActiveConnections());
    return null;
  }

  private void signInAsSystemAdmin() {
    UUID userId = UUID.randomUUID();
    String externalId = "ext-" + userId;
    db.update(
        "INSERT INTO identity_providers (name, protocol, metadata) VALUES ('test', 'OIDC', '{}')"
            + " ON CONFLICT (protocol) DO NOTHING");
    db.update(
        "INSERT INTO idp_users (id, identity_provider_id, external_id, username)"
            + " SELECT ?, id, ?, ? FROM identity_providers WHERE protocol = 'OIDC'",
        userId,
        externalId,
        externalId);
    db.update(
        "INSERT INTO role_bindings (id, role_name, subject_type, subject_id, scope_type)"
            + " VALUES (?, 'system:admin', 'USER', ?, 'SYSTEM')",
        UUID.randomUUID(),
        userId.toString());
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                new UserPrincipal(externalId, externalId, List.of()), null, List.of()));
  }

  private UUID library(UUID storageId) {
    ContentLibraryEntity library = new ContentLibraryEntity();
    library.setName("lib-" + UUID.randomUUID());
    library.setLibraryType("local");
    library.setAccessMode("read_write");
    library.setTenantId(ContentLibraryService.SYSTEM_TENANT_ID);
    library.setContentStorageId(storageId);
    library.setSyncStatus("idle");
    return libraries.save(library).getId();
  }

  private UUID item(UUID library) {
    ContentItemEntity item = new ContentItemEntity();
    item.setLibraryId(library);
    item.setName("ubuntu.iso");
    item.setContentType("iso");
    item.setContentStatus("pending");
    return items.save(item).getId();
  }

  private UUID initiate() throws Exception {
    ContentItemUploadInitiate body = new ContentItemUploadInitiate();
    body.setTotalSize((long) FILE.length);
    body.setChecksumAlgorithm("sha256");
    body.setExpectedChecksum(
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(FILE)));
    return uploads.initiatePlatform(libraryId, itemId, body).getId();
  }

  private String uploadPath(UUID uploadId) {
    return "/api/v1/platform/content-libraries/%s/items/%s/uploads/%s"
        .formatted(libraryId, itemId, uploadId);
  }

  /** A request that measures the connections in use each time its body is read. */
  private final class MeasuredBody extends MockHttpServletRequest {

    MeasuredBody(MockHttpServletRequest from) {
      super(from.getServletContext(), from.getMethod(), from.getRequestURI());
      setPathInfo(from.getPathInfo());
      setContentType(from.getContentType());
      addHeader("Content-Range", from.getHeader("Content-Range"));
    }

    @Override
    public ServletInputStream getInputStream() {
      ByteArrayInputStream in = new ByteArrayInputStream(FILE);
      return new ServletInputStream() {
        @Override
        public int read() {
          measure();
          return in.read();
        }

        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException();
        }
      };
    }
  }
}
