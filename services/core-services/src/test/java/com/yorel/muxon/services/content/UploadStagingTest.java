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
package com.yorel.muxon.services.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadStagingTest {

  private final UUID upload = UUID.randomUUID();
  @TempDir private Path parent;
  private UploadStaging staging;

  @BeforeEach
  void setUp() {
    staging = new UploadStaging(parent.resolve("uploads").toString());
  }

  private void write(long start, String part) throws IOException {
    staging.write(upload, start, part.length(), new ByteArrayInputStream(part.getBytes()));
  }

  @Test
  void aPartThatIsSentAgainReplacesTheUnfinishedOne() throws IOException {
    staging.create(upload);
    write(0, "one");
    assertThrows(
        IllegalArgumentException.class,
        () -> staging.write(upload, 3, 5, new ByteArrayInputStream("xx".getBytes())));

    write(3, "three");

    assertEquals("onethree", Files.readString(staging.file(upload)));
  }

  @Test
  void aFolderThatIsNotSharedIsReported() {
    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> write(3, "three"));

    assertTrue(error.getMessage().contains("must share"));
  }

  @Test
  void aGapInTheFileIsRefused() throws IOException {
    staging.create(upload);
    write(0, "one");

    assertThrows(IllegalStateException.class, () -> write(4, "five"));
  }

  @Test
  void onlyOldFilesWithoutAnOpenUploadAreDeleted() throws IOException {
    UUID open = UUID.randomUUID();
    UUID fresh = UUID.randomUUID();
    for (UUID id : List.of(upload, open, fresh)) {
      staging.create(id);
      if (id != fresh) {
        Files.setLastModifiedTime(
            staging.file(id), FileTime.from(Instant.now().minus(Duration.ofHours(2))));
      }
    }

    staging.deleteAllExcept(List.of(open));

    assertFalse(Files.exists(staging.file(upload)));
    assertTrue(Files.exists(staging.file(open)));
    assertTrue(Files.exists(staging.file(fresh)));
  }

  @Test
  void aMovedFileReplacesTheTarget() throws IOException {
    staging.create(upload);
    write(0, "new");
    Path target = parent.resolve("library/item/image.iso");
    Files.createDirectories(target.getParent());
    Files.writeString(target, "older and longer");

    UploadStaging.move(staging.file(upload), target);

    assertEquals("new", Files.readString(target));
    assertFalse(Files.exists(staging.file(upload)));
  }

  /** A link to itself cannot be opened, like a share that is away. */
  @Test
  void aFolderThatDoesNotWorkIsNamedAsTheImageStorage() throws IOException {
    Path loop = parent.resolve("loop");
    UploadStaging broken = new UploadStaging(Files.createSymbolicLink(loop, loop).toString());

    var create = assertThrows(ImageStorageUnavailableException.class, () -> broken.create(upload));
    var write =
        assertThrows(
            ImageStorageUnavailableException.class,
            () -> broken.write(upload, 0, 1, new ByteArrayInputStream(new byte[1])));

    for (var refused : List.of(create, write)) {
      assertEquals(503, refused.getStatusCode().value());
      assertTrue(refused.getReason().contains("image storage"), refused.getReason());
    }
  }

  @Test
  void aBrokenRequestIsNotBlamedOnTheImageStorage() {
    staging.create(upload);
    InputStream cutOff =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("Connection reset");
          }
        };

    assertThrows(UncheckedIOException.class, () -> staging.write(upload, 0, 1, cutOff));
  }
}
