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

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The files of uploads that are not complete, in a folder that all copies of Core share. */
@Component
class UploadStaging {

  private static final Logger log = LoggerFactory.getLogger(UploadStaging.class);
  private static final String SUFFIX = ".part";

  /** Younger files may belong to an upload that has just begun. */
  private static final Duration MIN_AGE = Duration.ofHours(1);

  private final Path folder;

  UploadStaging(
      @Value("${muxon.content-libraries.upload-staging-path:/var/lib/muxon/uploads}")
          String folder) {
    this.folder = Path.of(folder).toAbsolutePath().normalize();
  }

  Path file(UUID uploadId) {
    return folder.resolve(uploadId + SUFFIX);
  }

  void create(UUID uploadId) {
    try {
      Files.createDirectories(folder);
      Files.createFile(file(uploadId));
    } catch (IOException e) {
      throw new ImageStorageUnavailableException(e);
    }
  }

  /**
   * Writes one part and returns once it is on the disk.
   *
   * @throws IllegalArgumentException when the body ends too early
   * @throws UncheckedIOException when the body cannot be read
   * @throws ImageStorageUnavailableException when the folder does not work
   */
  void write(UUID uploadId, long start, long length, InputStream body) {
    Path path = file(uploadId);
    try {
      Files.size(path);
      writeTo(path, start, length, body);
    } catch (NoSuchFileException e) {
      throw new IllegalStateException(
          "The earlier parts of this upload are missing. When Core runs in several copies,"
              + " all of them must share "
              + folder);
    } catch (IOException e) {
      throw new ImageStorageUnavailableException(e);
    }
  }

  private static void writeTo(Path path, long start, long length, InputStream body)
      throws IOException {
    try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
      if (file.length() < start) {
        throw new IllegalStateException("The earlier parts of this upload are missing");
      }
      file.seek(start);
      byte[] buffer = new byte[64 * 1024];
      long left = length;
      while (left > 0) {
        int read;
        try {
          read = body.read(buffer, 0, (int) Math.min(buffer.length, left));
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        if (read < 0) {
          throw new IllegalArgumentException("Unexpected end of chunk body");
        }
        file.write(buffer, 0, read);
        left -= read;
      }
      file.getFD().sync();
    }
  }

  void delete(UUID uploadId) {
    delete(file(uploadId));
  }

  private static void delete(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      log.warn("Could not delete {}: {}", file, e.getMessage());
    }
  }

  /** Deletes the files of uploads that are over, however they ended. */
  void deleteAllExcept(Collection<UUID> open) {
    if (!Files.isDirectory(folder)) {
      return;
    }
    Set<Path> kept = new HashSet<>();
    open.forEach(id -> kept.add(file(id)));
    Instant recent = Instant.now().minus(MIN_AGE);
    try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*" + SUFFIX)) {
      for (Path file : files) {
        if (!kept.contains(file) && modified(file).isBefore(recent)) {
          log.info("Deleting {}, whose upload is over", file);
          delete(file);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Instant modified(Path file) throws IOException {
    try {
      return Files.getLastModifiedTime(file).toInstant();
    } catch (NoSuchFileException e) {
      return Instant.now();
    }
  }

  /** Moves a file so that the target is either as before or complete, whenever this is cut off. */
  static void move(Path from, Path to) throws IOException {
    Files.createDirectories(to.getParent());
    try {
      Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      // On another file system.
      Path copy = to.resolveSibling(from.getFileName() + ".tmp");
      Files.copy(from, copy, StandardCopyOption.REPLACE_EXISTING);
      Files.move(copy, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      Files.delete(from);
    }
  }
}
