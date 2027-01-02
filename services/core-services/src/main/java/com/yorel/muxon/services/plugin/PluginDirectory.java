/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.grpc.plugin.v1.ComputeProfile;
import com.yorel.muxon.grpc.plugin.v1.ComputeProfilePage;
import com.yorel.muxon.grpc.plugin.v1.DirectoryEntry;
import com.yorel.muxon.grpc.plugin.v1.DirectoryPage;
import com.yorel.muxon.grpc.plugin.v1.DirectoryRequest;
import com.yorel.muxon.grpc.plugin.v1.PluginDirectoryServiceGrpc;
import com.yorel.muxon.plugins.PluginManifest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** Names of what Muxon has, for plugins with {@code directory-reader}. */
@Component
class PluginDirectory extends PluginDirectoryServiceGrpc.PluginDirectoryServiceImplBase
    implements PluginHostModule {

  private static final int DEFAULT_PAGE = 500;
  private static final int MAX_PAGE = 1000;

  private final JdbcTemplate db;

  PluginDirectory(JdbcTemplate db) {
    this.db = db;
  }

  @Override
  public String capability() {
    return PluginManifest.DIRECTORY;
  }

  private record Page<T>(List<T> rows, String next) {}

  /**
   * @param query has the columns {@code id} as text, and what {@code mapper} reads
   */
  private <T> Page<T> page(
      DirectoryRequest request, String query, RowMapper<T> mapper, Function<T, String> id) {
    int size = request.getPageSize() == 0 ? DEFAULT_PAGE : request.getPageSize();
    if (size < 1 || size > MAX_PAGE) {
      throw invalid("page_size must be from 1 to " + MAX_PAGE);
    }
    String after;
    try {
      after =
          new String(Base64.getUrlDecoder().decode(request.getPageToken()), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw invalid("page_token is not one of Muxon");
    }
    // Ordered byte by byte, as the comparison with the last ID is.
    List<T> rows =
        db.query(
            "SELECT * FROM ("
                + query
                + ") q WHERE id COLLATE \"C\" > ?"
                + " ORDER BY id COLLATE \"C\" LIMIT ?",
            mapper,
            after,
            size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, "");
    }
    List<T> shown = rows.subList(0, size);
    return new Page<>(
        shown,
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(id.apply(shown.getLast()).getBytes(StandardCharsets.UTF_8)));
  }

  private static StatusRuntimeException invalid(String message) {
    return Status.INVALID_ARGUMENT.withDescription(message).asRuntimeException();
  }

  private void entries(
      DirectoryRequest request, String query, StreamObserver<DirectoryPage> answer) {
    try {
      Page<DirectoryEntry> page =
          page(
              request,
              query,
              (row, i) -> {
                String datacenter = row.getString("datacenter_id");
                return DirectoryEntry.newBuilder()
                    .setId(row.getString("id"))
                    .setName(row.getString("name"))
                    .setDatacenterId(datacenter == null ? "" : datacenter)
                    .build();
              },
              DirectoryEntry::getId);
      answer.onNext(
          DirectoryPage.newBuilder()
              .addAllEntries(page.rows())
              .setNextPageToken(page.next())
              .build());
      answer.onCompleted();
    } catch (StatusRuntimeException e) {
      answer.onError(e);
    }
  }

  @Override
  public void listTenants(DirectoryRequest request, StreamObserver<DirectoryPage> answer) {
    entries(
        request,
        "SELECT id::text AS id, COALESCE(NULLIF(display_name, ''), name) AS name,"
            + " NULL AS datacenter_id FROM tenants WHERE NOT is_system",
        answer);
  }

  @Override
  public void listDatacenters(DirectoryRequest request, StreamObserver<DirectoryPage> answer) {
    entries(request, "SELECT id::text AS id, name, NULL AS datacenter_id FROM datacenters", answer);
  }

  @Override
  public void listStorageClasses(DirectoryRequest request, StreamObserver<DirectoryPage> answer) {
    entries(
        request,
        "SELECT name::text AS id, name, NULL AS datacenter_id FROM storage_classes",
        answer);
  }

  @Override
  public void listDeviceTypes(DirectoryRequest request, StreamObserver<DirectoryPage> answer) {
    entries(
        request,
        "SELECT id::text AS id, name, datacenter_id::text AS datacenter_id FROM device_types",
        answer);
  }

  @Override
  public void listComputeProfiles(
      DirectoryRequest request, StreamObserver<ComputeProfilePage> answer) {
    try {
      Page<ComputeProfile> page =
          page(
              request,
              "SELECT p.id::text AS id, p.name, g.tenant_id::text AS tenant_id,"
                  + " COALESCE((p.spec->'cpu'->>'cores')::int, 0) AS cpus,"
                  + " COALESCE((p.spec->'memory'->>'sizeMb')::bigint, 0) AS memory_mb"
                  + " FROM compute_profiles p LEFT JOIN tenant_datacenter_grants g"
                  + " ON g.id = p.tenant_datacenter_grant_id",
              (row, i) -> {
                String tenant = row.getString("tenant_id");
                return ComputeProfile.newBuilder()
                    .setId(row.getString("id"))
                    .setName(row.getString("name"))
                    .setCpus(row.getInt("cpus"))
                    .setMemoryMb(row.getLong("memory_mb"))
                    .setTenantId(tenant == null ? "" : tenant)
                    .build();
              },
              ComputeProfile::getId);
      answer.onNext(
          ComputeProfilePage.newBuilder()
              .addAllProfiles(page.rows())
              .setNextPageToken(page.next())
              .build());
      answer.onCompleted();
    } catch (StatusRuntimeException e) {
      answer.onError(e);
    }
  }
}
