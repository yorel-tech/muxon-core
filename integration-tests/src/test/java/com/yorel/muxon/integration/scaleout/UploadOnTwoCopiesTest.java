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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.CoreServicesApplication;
import com.yorel.muxon.api.model.ContentItemUploadInitiate;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.ContentStorageEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ContentStorageRepository;
import com.yorel.muxon.integration.storage.StorageIntegrationTestBase;
import com.yorel.muxon.services.content.ContentItemUploadService;
import com.yorel.muxon.services.content.ContentLibraryProviderPathBuilder;
import com.yorel.muxon.services.content.ContentLibraryService;
import com.yorel.muxon.services.content.ContentStoragePathResolver;
import com.yorel.muxon.services.content.ContentUploadCleanupJob;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

/** An upload whose requests reach different copies of Core. */
@SpringBootTest(
    classes = CoreServicesApplication.class,
    properties = "spring.task.scheduling.enabled=false")
@ActiveProfiles("test")
class UploadOnTwoCopiesTest extends StorageIntegrationTestBase {

  private static final int PART = 200_000;
  private static final byte[] FILE = bytes(3 * PART + 17);

  private static SecondCore second;

  @Autowired private ContentItemUploadService one;
  @Autowired private ContentStorageRepository storages;
  @Autowired private ContentLibraryRepository libraries;
  @Autowired private ContentItemRepository items;
  @Autowired private ContentLibraryProviderPathBuilder paths;
  @Autowired private ContentStoragePathResolver resolver;
  @Autowired private ContentUploadCleanupJob cleanup;
  @Autowired private Environment environment;
  @Autowired private JdbcTemplate db;
  @TempDir private Path store;

  private ContentItemUploadService other;
  private UUID library;
  private UUID item;

  private static byte[] bytes(int length) {
    byte[] bytes = new byte[length];
    new Random(length).nextBytes(bytes);
    return bytes;
  }

  @BeforeAll
  static void start(@Autowired Environment environment) {
    second = new SecondCore(environment);
  }

  @AfterAll
  static void stop() {
    second.close();
  }

  @BeforeEach
  void setUp() {
    other = second.bean(ContentItemUploadService.class);
    ContentStorageEntity storage = new ContentStorageEntity();
    storage.setName("local-" + UUID.randomUUID());
    storage.setStorageType("local");
    storage.setConfig(Map.of("path", store.toString()));
    ContentLibraryEntity newLibrary = new ContentLibraryEntity();
    newLibrary.setName("lib-" + UUID.randomUUID());
    newLibrary.setLibraryType("local");
    newLibrary.setAccessMode("read_write");
    newLibrary.setTenantId(ContentLibraryService.SYSTEM_TENANT_ID);
    newLibrary.setContentStorageId(storages.save(storage).getId());
    newLibrary.setSyncStatus("idle");
    library = libraries.save(newLibrary).getId();
    item = item("iso", null);
  }

  private UUID item(String type, Map<String, Object> template) {
    ContentItemEntity newItem = new ContentItemEntity();
    newItem.setLibraryId(library);
    newItem.setName("image-" + UUID.randomUUID());
    newItem.setContentType(type);
    newItem.setContentStatus("pending");
    newItem.setTemplateSpec(template);
    return items.save(newItem).getId();
  }

  private UUID begin(ContentItemUploadService core, byte[] file) throws Exception {
    ContentItemUploadInitiate request = new ContentItemUploadInitiate();
    request.setTotalSize((long) file.length);
    request.setChecksumAlgorithm("sha256");
    request.setExpectedChecksum(
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file)));
    return core.initiatePlatform(library, item, request).getId();
  }

  private int send(ContentItemUploadService core, UUID upload, byte[] file, int start) {
    int end = Math.min(start + PART, file.length);
    return core.putChunkPlatform(
        library,
        item,
        upload,
        "bytes " + start + "-" + (end - 1) + "/" + file.length,
        new ByteArrayResource(Arrays.copyOfRange(file, start, end)));
  }

  private void sendAll(ContentItemUploadService core, UUID upload, byte[] file) {
    for (int start = 0; start < file.length; start += PART) {
      assertEquals(200, send(core, upload, file, start));
    }
  }

  private Path stored() {
    ContentItemEntity stored = items.findById(item).orElseThrow();
    paths.applyProviderPaths(stored);
    return resolver.artifactRootForLibrary(library).resolve(stored.getProviderRelativePath());
  }

  private Path staged(UUID upload) {
    return Path.of(environment.getProperty("muxon.content-libraries.upload-staging-path"))
        .resolve(upload + ".part");
  }

  private String status() {
    return items.findById(item).orElseThrow().getContentStatus();
  }

  @Test
  void eachPartMayReachAnotherCopy() throws Exception {
    UUID upload = begin(one, FILE);
    assertEquals(200, send(other, upload, FILE, 0));
    assertEquals(PART, one.getPlatform(library, item, upload).getUploadedBytes());
    assertEquals(200, send(one, upload, FILE, PART));
    assertEquals(308, send(other, upload, FILE, 3 * PART), "a part is missing in between");
    assertEquals(200, send(other, upload, FILE, 2 * PART));
    assertEquals(200, send(one, upload, FILE, 3 * PART));

    other.completePlatform(library, item, upload);

    assertArrayEquals(FILE, Files.readAllBytes(stored()));
    assertEquals("available", status());
    assertFalse(Files.exists(staged(upload)));
    // The client did not get the answer and asks again.
    assertDoesNotThrow(() -> one.completePlatform(library, item, upload));
  }

  /** A link to itself cannot be opened, like a network share that is away. */
  @Test
  void anUploadGoesOnAfterTheImageStorageWasAway() throws Exception {
    UUID upload = begin(one, FILE);
    assertEquals(200, send(other, upload, FILE, 0));
    Path folder = staged(upload).getParent();
    Path away = folder.resolveSibling("uploads-away-" + upload);
    Files.move(folder, away);
    Files.createSymbolicLink(folder, folder);
    try {
      var refused =
          assertThrows(ResponseStatusException.class, () -> send(one, upload, FILE, PART));
      assertEquals(503, refused.getStatusCode().value());
      assertTrue(refused.getReason().contains("image storage"), refused.getReason());
      assertEquals(PART, other.getPlatform(library, item, upload).getUploadedBytes());
    } finally {
      Files.delete(folder);
      Files.move(away, folder);
    }

    for (int start = PART; start < FILE.length; start += PART) {
      assertEquals(200, send(one, upload, FILE, start));
    }
    one.completePlatform(library, item, upload);

    assertArrayEquals(FILE, Files.readAllBytes(stored()));
  }

  @Test
  void onePartSentTwiceAtOnceIsStoredOnce() throws Exception {
    UUID upload = begin(one, FILE);
    try (var threads = Executors.newFixedThreadPool(2)) {
      for (int start = 0; start < FILE.length; start += PART) {
        int from = start;
        List<Callable<Integer>> both =
            List.of(() -> send(one, upload, FILE, from), () -> send(other, upload, FILE, from));
        for (var answer : threads.invokeAll(both)) {
          assertTrue(List.of(200, 308).contains(answer.get()));
        }
        assertEquals(
            Math.min(from + PART, FILE.length),
            one.getPlatform(library, item, upload).getUploadedBytes());
      }
    }
    one.completePlatform(library, item, upload);

    assertArrayEquals(FILE, Files.readAllBytes(stored()));
  }

  @Test
  void aCopyThatDiedAfterMovingTheFileIsContinued() throws Exception {
    UUID upload = begin(one, FILE);
    sendAll(one, upload, FILE);
    Files.createDirectories(stored().getParent());
    Files.move(staged(upload), stored());

    other.completePlatform(library, item, upload);

    assertEquals("available", status());
    assertArrayEquals(FILE, Files.readAllBytes(stored()));
  }

  @Test
  void aWrongChecksumEndsTheUpload() throws Exception {
    UUID upload = begin(one, FILE);
    sendAll(one, upload, FILE);
    Files.write(staged(upload), bytes(FILE.length - 1));

    assertThrows(
        IllegalArgumentException.class, () -> other.completePlatform(library, item, upload));

    assertThrows(EntityNotFoundException.class, () -> one.getPlatform(library, item, upload));
    assertFalse(Files.exists(staged(upload)));
    assertEquals("pending", status());
  }

  @Test
  void theDisksOfATemplateMayBeCompletedOnTwoCopiesAtOnce() throws Exception {
    item =
        item(
            "vm_template",
            Map.of("spec", Map.of("disks", List.of(Map.of("name", "a"), Map.of("name", "b")))));
    byte[] otherDisk = bytes(PART / 2);
    UUID first = begin(one, FILE);
    UUID next = begin(other, otherDisk);
    sendAll(one, first, FILE);
    sendAll(other, next, otherDisk);

    try (var threads = Executors.newFixedThreadPool(2)) {
      List<Callable<Void>> both =
          List.of(
              () -> {
                one.completePlatform(library, item, first);
                return null;
              },
              () -> {
                other.completePlatform(library, item, next);
                return null;
              });
      for (var result : threads.invokeAll(both)) {
        result.get();
      }
    }

    assertEquals("available", status());
    try (var disks = Files.list(stored().getParent().resolve("disks"))) {
      assertEquals(
          List.of((long) PART / 2, (long) FILE.length),
          disks
              .filter(disk -> disk.toString().endsWith(".qcow2"))
              .map(disk -> disk.toFile().length())
              .sorted()
              .toList());
    }
  }

  @Test
  void expiredUploadsAreRemovedWithTheirFiles() throws Exception {
    UUID expired = begin(one, FILE);
    UUID open = begin(other, FILE);
    FileTime old = FileTime.from(Instant.now().minus(Duration.ofHours(25)));
    Files.setLastModifiedTime(staged(expired), old);
    Files.setLastModifiedTime(staged(open), old);
    db.update("UPDATE content_uploads SET expires_at = now() WHERE id = ?", expired);

    assertThrows(EntityNotFoundException.class, () -> send(one, expired, FILE, 0));
    cleanup.removeExpiredUploads();

    assertFalse(Files.exists(staged(expired)));
    assertTrue(Files.exists(staged(open)));
  }
}
