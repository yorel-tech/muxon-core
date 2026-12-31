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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The state of the uploads of library files, which all copies of Core share. */
@Repository
class ContentUploads {

  /**
   * @param tenantId null for an upload to a platform library
   * @param uploadedBytes how much was written completely
   * @param diskIndex the disk of a VM template that the file becomes, once that is decided
   */
  record Upload(
      UUID id,
      UUID libraryId,
      UUID itemId,
      UUID tenantId,
      long totalSize,
      long uploadedBytes,
      long chunkSize,
      String expectedChecksum,
      Integer diskIndex,
      boolean completed,
      Instant expiresAt) {}

  private final JdbcTemplate db;

  ContentUploads(JdbcTemplate db) {
    this.db = db;
  }

  void add(Upload upload) {
    db.update(
        "INSERT INTO content_uploads (id, library_id, item_id, tenant_id, total_size, chunk_size,"
            + " expected_checksum, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        upload.id(),
        upload.libraryId(),
        upload.itemId(),
        upload.tenantId(),
        upload.totalSize(),
        upload.chunkSize(),
        upload.expectedChecksum(),
        Timestamp.from(upload.expiresAt()));
  }

  Optional<Upload> find(UUID id) {
    return db
        .query(
            "SELECT * FROM content_uploads WHERE id = ? AND expires_at > now()",
            ContentUploads::toUpload,
            id)
        .stream()
        .findFirst();
  }

  /** Counts a part as received, unless another request has moved the upload on. */
  boolean advance(UUID id, long from, long to) {
    return db.update(
            "UPDATE content_uploads SET uploaded_bytes = ? WHERE id = ? AND uploaded_bytes = ?",
            to,
            id,
            from)
        == 1;
  }

  void setDiskIndex(UUID id, int index) {
    db.update("UPDATE content_uploads SET disk_index = ? WHERE id = ?", index, id);
  }

  void complete(UUID id) {
    db.update("UPDATE content_uploads SET completed = TRUE WHERE id = ?", id);
  }

  void remove(UUID id) {
    db.update("DELETE FROM content_uploads WHERE id = ?", id);
  }

  void removeExpired() {
    db.update("DELETE FROM content_uploads WHERE expires_at <= now()");
  }

  /** The uploads whose file may still be needed. */
  List<UUID> open() {
    return db.queryForList("SELECT id FROM content_uploads WHERE NOT completed", UUID.class);
  }

  private static Upload toUpload(ResultSet row, int index) throws SQLException {
    return new Upload(
        row.getObject("id", UUID.class),
        row.getObject("library_id", UUID.class),
        row.getObject("item_id", UUID.class),
        row.getObject("tenant_id", UUID.class),
        row.getLong("total_size"),
        row.getLong("uploaded_bytes"),
        row.getLong("chunk_size"),
        row.getString("expected_checksum"),
        row.getObject("disk_index", Integer.class),
        row.getBoolean("completed"),
        row.getTimestamp("expires_at").toInstant());
  }
}
