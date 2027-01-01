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

import com.yorel.muxon.api.model.ContentItemDownloadLink;
import com.yorel.muxon.api.model.ContentItemUploadInitiate;
import com.yorel.muxon.api.model.ContentItemUploadSession;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.model.ContentItemEntity;
import com.yorel.muxon.db.model.ContentLibraryEntity;
import com.yorel.muxon.db.model.ContentStorageEntity;
import com.yorel.muxon.db.repository.ContentItemRepository;
import com.yorel.muxon.db.repository.ContentLibraryRepository;
import com.yorel.muxon.db.repository.ContentStorageRepository;
import com.yorel.muxon.services.content.ContentUploads.Upload;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class ContentItemUploadService {

  private static final long MAX_UPLOAD_BYTES = 50L * 1024 * 1024 * 1024;
  private static final int SESSION_TTL_HOURS = 24;
  private static final Duration OTHER_DISK_WAIT = Duration.ofMinutes(10);
  private static final Pattern CONTENT_RANGE =
      Pattern.compile("^bytes\\s+(\\d+)-(\\d+)/(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);

  private final ContentLibraryService contentLibraryService;
  private final ContentItemService contentItemService;
  private final ContentItemRepository contentItemRepository;
  private final ContentLibraryProviderPathBuilder pathBuilder;
  private final ContentStoragePathResolver contentStoragePathResolver;
  private final ContentLibraryRepository contentLibraryRepository;
  private final ContentStorageRepository contentStorageRepository;
  private final ContentStorageS3Uploader contentStorageS3Uploader;
  private final ContentItemUploadCompletionHandler completionHandler;
  private final ContentUploads uploads;
  private final UploadStaging staging;
  private final ExclusiveWork work;

  public ContentItemUploadService(
      ContentLibraryService contentLibraryService,
      ContentItemService contentItemService,
      ContentItemRepository contentItemRepository,
      ContentLibraryProviderPathBuilder pathBuilder,
      ContentStoragePathResolver contentStoragePathResolver,
      ContentLibraryRepository contentLibraryRepository,
      ContentStorageRepository contentStorageRepository,
      ContentStorageS3Uploader contentStorageS3Uploader,
      ContentItemUploadCompletionHandler completionHandler,
      ContentUploads uploads,
      UploadStaging staging,
      ExclusiveWork work) {
    this.contentLibraryService = contentLibraryService;
    this.contentItemService = contentItemService;
    this.contentItemRepository = contentItemRepository;
    this.pathBuilder = pathBuilder;
    this.contentStoragePathResolver = contentStoragePathResolver;
    this.contentLibraryRepository = contentLibraryRepository;
    this.contentStorageRepository = contentStorageRepository;
    this.contentStorageS3Uploader = contentStorageS3Uploader;
    this.completionHandler = completionHandler;
    this.uploads = uploads;
    this.staging = staging;
    this.work = work;
  }

  /** Returns a file URI to the stored artifact (client may use as download hint). */
  public ContentItemDownloadLink buildDownloadLink(UUID libraryId, UUID itemId) {
    ContentItemEntity item =
        contentItemRepository
            .findById(itemId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + itemId));
    if (!item.getLibraryId().equals(libraryId)) {
      throw new EntityNotFoundException("Content item not found: " + itemId);
    }
    if (!"available".equalsIgnoreCase(item.getContentStatus())) {
      throw new IllegalArgumentException("Content is not available for download");
    }
    String relative = item.getProviderRelativePath();
    if (relative == null || relative.isBlank()) {
      pathBuilder.applyProviderPaths(item);
      relative = item.getProviderRelativePath();
    }
    if (relative == null || relative.isBlank()) {
      throw new IllegalStateException("Could not resolve storage path for content item");
    }
    ContentLibraryEntity library =
        contentLibraryRepository
            .findById(libraryId)
            .orElseThrow(
                () -> new EntityNotFoundException("Content library not found: " + libraryId));
    ContentStorageEntity storage =
        contentStorageRepository
            .findById(library.getContentStorageId())
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Content storage not found for library: " + libraryId));

    if (contentStorageS3Uploader.isS3(storage)) {
      URI uri = contentStorageS3Uploader.objectUri(storage, relative);
      ContentItemDownloadLink link = new ContentItemDownloadLink();
      link.setUrl(uri);
      return link;
    }

    Path root =
        contentStoragePathResolver.artifactRootForLibrary(libraryId).toAbsolutePath().normalize();
    Path dest = root.resolve(relative).normalize();
    if (!dest.startsWith(root)) {
      throw new IllegalStateException("Refusing to expose path outside artifact root");
    }
    URI uri = dest.toUri();
    ContentItemDownloadLink link = new ContentItemDownloadLink();
    link.setUrl(uri);
    return link;
  }

  public ContentItemUploadSession initiatePlatform(
      UUID libraryId, UUID itemId, ContentItemUploadInitiate body) {
    contentLibraryService.requirePlatformLibrary(libraryId);
    contentItemService.assertItemInLibrary(libraryId, itemId);
    return initiate(libraryId, itemId, null, body);
  }

  public ContentItemUploadSession initiateTenant(
      UUID tenantId, UUID libraryId, UUID itemId, ContentItemUploadInitiate body) {
    contentLibraryService.requireWriteAccess(tenantId, libraryId);
    contentItemService.assertItemInLibrary(libraryId, itemId);
    return initiate(libraryId, itemId, tenantId, body);
  }

  private ContentItemUploadSession initiate(
      UUID libraryId, UUID itemId, UUID tenantId, ContentItemUploadInitiate body) {
    validateInitiate(body);
    long chunkSize =
        body.getChunkSizeHint() != null && body.getChunkSizeHint() > 0
            ? body.getChunkSizeHint()
            : 64L * 1024 * 1024;
    Upload upload =
        new Upload(
            UUID.randomUUID(),
            libraryId,
            itemId,
            tenantId,
            body.getTotalSize(),
            0,
            chunkSize,
            body.getExpectedChecksum().trim().toLowerCase(Locale.ROOT),
            null,
            false,
            Instant.now().plus(SESSION_TTL_HOURS, ChronoUnit.HOURS));
    staging.create(upload.id());
    uploads.add(upload);
    return toDto(upload);
  }

  private void validateInitiate(ContentItemUploadInitiate body) {
    if (body.getTotalSize() == null || body.getTotalSize() < 1) {
      throw new IllegalArgumentException("totalSize must be positive");
    }
    if (body.getTotalSize() > MAX_UPLOAD_BYTES) {
      throw new IllegalArgumentException("totalSize exceeds maximum allowed upload size");
    }
    if (body.getChecksumAlgorithm() == null || body.getChecksumAlgorithm().isBlank()) {
      throw new IllegalArgumentException("checksumAlgorithm is required");
    }
    if (!"sha256".equalsIgnoreCase(body.getChecksumAlgorithm().trim())) {
      throw new IllegalArgumentException("Only sha256 checksumAlgorithm is supported");
    }
    if (body.getExpectedChecksum() == null || body.getExpectedChecksum().isBlank()) {
      throw new IllegalArgumentException("expectedChecksum is required");
    }
    String hex = body.getExpectedChecksum().trim().toLowerCase();
    if (!hex.matches("[a-f0-9]{64}")) {
      throw new IllegalArgumentException("expectedChecksum must be 64 hex characters (sha256)");
    }
  }

  public ContentItemUploadSession getPlatform(UUID libraryId, UUID itemId, UUID uploadId) {
    return getSession(libraryId, itemId, null, uploadId);
  }

  public ContentItemUploadSession getTenant(
      UUID tenantId, UUID libraryId, UUID itemId, UUID uploadId) {
    return getSession(libraryId, itemId, tenantId, uploadId);
  }

  private ContentItemUploadSession getSession(
      UUID libraryId, UUID itemId, UUID tenantId, UUID uploadId) {
    return toDto(openUpload(libraryId, itemId, tenantId, uploadId));
  }

  private Upload openUpload(UUID libraryId, UUID itemId, UUID tenantId, UUID uploadId) {
    Upload upload = upload(libraryId, itemId, tenantId, uploadId);
    if (upload.completed()) {
      throw notFound(uploadId);
    }
    return upload;
  }

  private Upload upload(UUID libraryId, UUID itemId, UUID tenantId, UUID uploadId) {
    return uploads
        .find(uploadId)
        .filter(upload -> upload.libraryId().equals(libraryId))
        .filter(upload -> upload.itemId().equals(itemId))
        .filter(upload -> Objects.equals(upload.tenantId(), tenantId))
        .orElseThrow(() -> notFound(uploadId));
  }

  private static EntityNotFoundException notFound(UUID uploadId) {
    return new EntityNotFoundException("Upload session not found: " + uploadId);
  }

  /**
   * @return HTTP status 200 (chunk stored) or 308 (resume — client should re-read session)
   */
  public int putChunkPlatform(
      UUID libraryId, UUID itemId, UUID uploadId, String contentRange, Resource body) {
    return putChunk(libraryId, itemId, null, uploadId, contentRange, body);
  }

  public int putChunkTenant(
      UUID tenantId,
      UUID libraryId,
      UUID itemId,
      UUID uploadId,
      String contentRange,
      Resource body) {
    return putChunk(libraryId, itemId, tenantId, uploadId, contentRange, body);
  }

  private int putChunk(
      UUID libraryId,
      UUID itemId,
      UUID tenantId,
      UUID uploadId,
      String contentRange,
      Resource body) {
    Upload seen = openUpload(libraryId, itemId, tenantId, uploadId);
    if (contentRange == null || contentRange.isBlank()) {
      throw new IllegalArgumentException("Content-Range header is required");
    }
    Matcher m = CONTENT_RANGE.matcher(contentRange.trim());
    if (!m.matches()) {
      throw new IllegalArgumentException("Invalid Content-Range header");
    }
    long start = Long.parseLong(m.group(1));
    long end = Long.parseLong(m.group(2));
    long total = Long.parseLong(m.group(3));
    if (total != seen.totalSize()) {
      throw new IllegalArgumentException("Content-Range total does not match session totalSize");
    }
    if (start > end || end >= seen.totalSize()) {
      throw new IllegalArgumentException("Invalid Content-Range byte interval");
    }
    long chunkLen = end - start + 1;

    Optional<ExclusiveWork.Claim> free = work.tryClaim("upload:" + uploadId);
    if (free.isEmpty()) {
      return 308;
    }
    try (ExclusiveWork.Claim claim = free.get()) {
      long received = openUpload(libraryId, itemId, tenantId, uploadId).uploadedBytes();
      if (start < received) {
        if (end < received) {
          return 200;
        }
        throw new IllegalArgumentException(
            "Content-Range overlaps already uploaded data; resume from " + received);
      }
      if (start > received) {
        return 308;
      }
      try (InputStream in = body.getInputStream()) {
        staging.write(uploadId, start, chunkLen, in);
      } catch (IOException | UncheckedIOException e) {
        throw new IllegalStateException("Failed to store upload chunk", e);
      }
      return uploads.advance(uploadId, received, end + 1) ? 200 : 308;
    }
  }

  public void completePlatform(UUID libraryId, UUID itemId, UUID uploadId) {
    complete(libraryId, itemId, null, uploadId);
  }

  public void completeTenant(UUID tenantId, UUID libraryId, UUID itemId, UUID uploadId) {
    complete(libraryId, itemId, tenantId, uploadId);
  }

  /**
   * Not transactional: hashing and storing a large file takes minutes, and no database connection
   * may be held for that long. The item is updated once the file is in place.
   *
   * <p>Core can die at any point of this. The client then asks again, and another copy goes on.
   */
  private void complete(UUID libraryId, UUID itemId, UUID tenantId, UUID uploadId) {
    if (upload(libraryId, itemId, tenantId, uploadId).completed()) {
      return;
    }
    Optional<ExclusiveWork.Claim> free = work.tryClaim("upload:" + uploadId);
    if (free.isEmpty()) {
      throw new IllegalStateException("This upload is being written or completed by a request");
    }
    try (ExclusiveWork.Claim claim = free.get()) {
      Upload upload = upload(libraryId, itemId, tenantId, uploadId);
      if (upload.completed()) {
        return;
      }
      if (upload.uploadedBytes() != upload.totalSize()) {
        throw new IllegalArgumentException(
            "Upload incomplete: received "
                + upload.uploadedBytes()
                + " of "
                + upload.totalSize()
                + " bytes");
      }
      store(upload);
      uploads.complete(uploadId);
      staging.delete(uploadId);
    }
  }

  private void store(Upload upload) {
    UUID libraryId = upload.libraryId();
    UUID itemId = upload.itemId();
    ContentItemEntity item =
        contentItemRepository
            .findById(itemId)
            .orElseThrow(() -> new EntityNotFoundException("Content item not found: " + itemId));
    if (!item.getLibraryId().equals(libraryId)) {
      throw new IllegalArgumentException("Item does not belong to library");
    }

    pathBuilder.applyProviderPaths(item);
    String relative = item.getProviderRelativePath();
    if (relative == null || relative.isBlank()) {
      throw new IllegalStateException("Could not resolve provider path for item");
    }

    ContentLibraryEntity library =
        contentLibraryRepository
            .findById(libraryId)
            .orElseThrow(
                () -> new EntityNotFoundException("Content library not found: " + libraryId));
    ContentStorageEntity storage =
        contentStorageRepository
            .findById(library.getContentStorageId())
            .orElseThrow(
                () ->
                    new EntityNotFoundException(
                        "Content storage not found for library: " + libraryId));

    Path staged = staging.file(upload.id());
    if ("vm_template".equalsIgnoreCase(item.getContentType())) {
      storeTemplateDisk(library, storage, upload);
      return;
    }

    if (contentStorageS3Uploader.isS3(storage)) {
      requireChecksum(upload, staged);
      contentStorageS3Uploader.uploadObject(storage, staged, relative);
      markAvailable(item, upload);
      return;
    }

    Path root =
        contentStoragePathResolver.artifactRootForLibrary(libraryId).toAbsolutePath().normalize();
    Path dest = root.resolve(relative).normalize();
    if (!dest.startsWith(root)) {
      throw new IllegalStateException("Refusing to write outside artifact root");
    }
    // An earlier attempt may have moved the file already.
    boolean moved = !Files.exists(staged) && Files.exists(dest);
    requireChecksum(upload, moved ? dest : staged);
    if (!moved) {
      try {
        UploadStaging.move(staged, dest);
      } catch (IOException e) {
        throw new ImageStorageUnavailableException(e);
      }
    }
    markAvailable(item, upload);
  }

  /** One disk at a time, because the disks of a template share its item. */
  private void storeTemplateDisk(
      ContentLibraryEntity library, ContentStorageEntity storage, Upload upload) {
    Path staged = staging.file(upload.id());
    try (ExclusiveWork.Claim claim =
        work.claim("template-disks:" + upload.itemId(), OTHER_DISK_WAIT)) {
      ContentItemEntity item = contentItemRepository.findById(upload.itemId()).orElseThrow();
      pathBuilder.applyProviderPaths(item);
      int index;
      if (upload.diskIndex() != null) {
        index = upload.diskIndex();
      } else {
        index = completionHandler.nextDiskIndex(library, storage, item);
        uploads.setDiskIndex(upload.id(), index);
      }
      Path dest = completionHandler.localDiskPath(library, storage, item, index);
      boolean moved = dest != null && !Files.exists(staged) && Files.exists(dest);
      requireChecksum(upload, moved ? dest : staged);
      completionHandler.finalizeVmTemplateDiskUpload(
          library,
          storage,
          item,
          index,
          moved ? null : staged,
          upload.totalSize(),
          upload.expectedChecksum());
    } catch (IllegalArgumentException e) {
      abandon(upload);
      throw e;
    }
  }

  private void requireChecksum(Upload upload, Path file) {
    String actual;
    try {
      actual = sha256Hex(file);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to verify checksum", e);
    }
    if (!actual.equalsIgnoreCase(upload.expectedChecksum())) {
      abandon(upload);
      throw new IllegalArgumentException("Checksum mismatch after upload");
    }
  }

  /** Updates a fresh copy of the item, which may have been edited while its file was stored. */
  private void markAvailable(ContentItemEntity stored, Upload upload) {
    ContentItemEntity item =
        contentItemRepository
            .findById(stored.getId())
            .orElseThrow(
                () -> new EntityNotFoundException("Content item not found: " + stored.getId()));
    item.setMuxonInstanceSegment(stored.getMuxonInstanceSegment());
    item.setProviderRelativePath(stored.getProviderRelativePath());
    item.setSizeBytes(upload.totalSize());
    item.setChecksum(upload.expectedChecksum());
    item.setChecksumAlgorithm("sha256");
    item.setContentStatus("available");
    item.setLastReplicatedAt(Instant.now());
    contentItemRepository.save(item);
  }

  private void abandon(Upload upload) {
    uploads.remove(upload.id());
    staging.delete(upload.id());
  }

  private static ContentItemUploadSession toDto(Upload upload) {
    ContentItemUploadSession dto =
        new ContentItemUploadSession(
            upload.id(),
            "active",
            upload.totalSize(),
            upload.uploadedBytes(),
            "sha256",
            upload.expectedChecksum());
    dto.setItemId(upload.itemId());
    dto.setChunkSize(upload.chunkSize());
    dto.setExpiresAt(OffsetDateTime.ofInstant(upload.expiresAt(), ZoneOffset.UTC));
    return dto;
  }

  private static String sha256Hex(Path file) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    try (InputStream in = Files.newInputStream(file);
        DigestInputStream din = new DigestInputStream(in, md)) {
      byte[] buf = new byte[8192];
      while (din.read(buf) >= 0) {
        // digest only
      }
    }
    return HexFormat.of().formatHex(md.digest());
  }
}
