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
package com.yorel.muxon.sample;

import com.yorel.muxon.grpc.plugin.v1.ApiRequest;
import com.yorel.muxon.grpc.plugin.v1.ApiResponse;
import com.yorel.muxon.grpc.plugin.v1.CheckRequest;
import com.yorel.muxon.grpc.plugin.v1.CheckResponse;
import com.yorel.muxon.grpc.plugin.v1.DirectoryEntry;
import com.yorel.muxon.grpc.plugin.v1.DirectoryPage;
import com.yorel.muxon.grpc.plugin.v1.DirectoryRequest;
import com.yorel.muxon.grpc.plugin.v1.PluginDirectoryServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginEmailServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.SendEmailRequest;
import com.yorel.muxon.grpc.plugin.v1.SendEmailResponse;
import com.yorel.muxon.plugin.sdk.DatabaseIdentityStore;
import com.yorel.muxon.plugin.sdk.FolderIdentityStore;
import com.yorel.muxon.plugin.sdk.IdentityStore;
import com.yorel.muxon.plugin.sdk.MuxonPlugin;
import com.yorel.muxon.plugin.sdk.PluginApi;
import com.yorel.muxon.plugin.sdk.PluginChecks;
import com.yorel.muxon.plugin.sdk.PluginPages;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** A small plugin that uses every capability of Core. Copy it to start one of your own. */
public final class SamplePlugin implements AutoCloseable {

  public static final String NAME = "sample";
  public static final String VERSION = "1.0.0";

  /** A check refuses what has this text in the name of its content. */
  static final String FORBIDDEN = "forbidden";

  private final Faults faults;
  private final Items items;
  private final MuxonPlugin plugin;

  /** Where the plugin finds Muxon, and where it keeps its data. */
  public record Settings(
      String version,
      int port,
      String muxon,
      IdentityStore firstCertificate,
      IdentityStore store,
      DataSource database) {}

  public SamplePlugin(Settings settings, Faults faults) throws IOException {
    this.faults = faults;
    this.items = new Items(settings.database());
    this.plugin =
        MuxonPlugin.named(NAME, settings.version())
            .port(settings.port())
            .muxon(settings.muxon())
            .firstCertificate(settings.firstCertificate())
            .store(settings.store())
            .health(() -> faults.unhealthy)
            .service(
                new PluginApi()
                    .on("TENANT", "GET", "/items", api(this::list))
                    .on("TENANT", "GET", "/items/{id}", api(this::get))
                    .on("TENANT", "POST", "/items", api(this::add))
                    .on("TENANT", "GET", "/report", api(this::report))
                    .on("SYSTEM", "GET", "/overview", api(this::overview))
                    .on("SYSTEM", "POST", "/notices", api(this::notice)))
            .service(new PluginChecks().on("VM_CREATE", this::check))
            .service(
                new PluginPages()
                    .module("items", () -> resource("pages/items.js"))
                    .module("overview", () -> resource("pages/overview.js"))
                    .module("tenant", () -> resource("pages/tenant.js")))
            .start();
  }

  public static void main(String[] args) throws Exception {
    Map<String, String> env = System.getenv();
    DataSource database = null;
    if (env.containsKey("DATABASE_URL")) {
      PGSimpleDataSource postgres = new PGSimpleDataSource();
      postgres.setUrl(env.get("DATABASE_URL"));
      postgres.setUser(env.get("DATABASE_USER"));
      postgres.setPassword(env.get("DATABASE_PASSWORD"));
      database = postgres;
    }
    SamplePlugin sample =
        new SamplePlugin(
            new Settings(
                VERSION,
                Integer.parseInt(env.getOrDefault("PORT", "9100")),
                env.getOrDefault("MUXON_ADDRESS", "localhost:9095"),
                new FolderIdentityStore(
                    Path.of(env.getOrDefault("CERTIFICATE_FOLDER", "/run/secrets/plugin"))),
                database == null ? null : new DatabaseIdentityStore(database),
                database),
            new Faults());
    Runtime.getRuntime().addShutdownHook(new Thread(sample::close));
    Thread.currentThread().join();
  }

  /** The manifest, which an administrator registers in Muxon. */
  public static String manifest() {
    return new String(resource("plugin.yaml"), StandardCharsets.UTF_8);
  }

  private static byte[] resource(String name) {
    try (InputStream file = SamplePlugin.class.getClassLoader().getResourceAsStream(name)) {
      return file.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public MuxonPlugin plugin() {
    return plugin;
  }

  private Function<ApiRequest, ApiResponse> api(Function<ApiRequest, ApiResponse> handler) {
    return request -> {
      faults.apply();
      return faults.wrongAnswers
          ? PluginApi.file("text/html", "", "<h1>A page</h1>".getBytes(StandardCharsets.UTF_8))
          : handler.apply(request);
    };
  }

  private ApiResponse list(ApiRequest request) {
    String list =
        items.of(request.getTenantId()).stream()
            .map(SamplePlugin::json)
            .collect(Collectors.joining(","));
    return PluginApi.json(
        200,
        "{\"items\":[%s],\"user\":%s,\"permissions\":[%s]}"
            .formatted(
                list,
                quoted(request.getUser().getName()),
                request.getUser().getPermissionsList().stream()
                    .map(SamplePlugin::quoted)
                    .collect(Collectors.joining(","))));
  }

  private ApiResponse get(ApiRequest request) {
    String id = request.getPathValuesOrThrow("id");
    return items.of(request.getTenantId()).stream()
        .filter(item -> item.id().equals(id))
        .findFirst()
        .map(item -> PluginApi.json(200, json(item)))
        .orElseGet(() -> problem(404, "There is no such item"));
  }

  private ApiResponse add(ApiRequest request) {
    String text = value(request, "text");
    return text == null || text.isBlank()
        ? problem(422, "An item needs a text")
        : PluginApi.json(201, json(items.add(request.getTenantId(), text)));
  }

  private ApiResponse report(ApiRequest request) {
    String csv =
        items.of(request.getTenantId()).stream()
            .map(item -> item.id() + ",\"" + item.text().replace("\"", "\"\"") + "\"\n")
            .collect(Collectors.joining("", "id,text\n", ""));
    return PluginApi.file("text/csv", "sample.csv", csv.getBytes(StandardCharsets.UTF_8));
  }

  private ApiResponse overview(ApiRequest request) {
    List<Items.Item> all = items.all();
    String list =
        tenants().stream()
            .map(
                tenant ->
                    "{\"id\":%s,\"name\":%s,\"items\":%d}"
                        .formatted(
                            quoted(tenant.getId()),
                            quoted(tenant.getName()),
                            all.stream()
                                .filter(item -> item.tenantId().equals(tenant.getId()))
                                .count()))
            .collect(Collectors.joining(","));
    return PluginApi.json(200, "{\"tenants\":[" + list + "]}");
  }

  private List<DirectoryEntry> tenants() {
    List<DirectoryEntry> tenants = new ArrayList<>();
    String token = "";
    do {
      DirectoryPage page =
          PluginDirectoryServiceGrpc.newBlockingStub(plugin.muxon())
              .withDeadlineAfter(10, TimeUnit.SECONDS)
              .listTenants(DirectoryRequest.newBuilder().setPageToken(token).build());
      tenants.addAll(page.getEntriesList());
      token = page.getNextPageToken();
    } while (!token.isEmpty());
    return tenants;
  }

  private ApiResponse notice(ApiRequest request) {
    try {
      SendEmailResponse sent =
          PluginEmailServiceGrpc.newBlockingStub(plugin.muxon())
              .withDeadlineAfter(25, TimeUnit.SECONDS)
              .sendEmail(
                  SendEmailRequest.newBuilder()
                      .setOperationId(value(request, "operationId"))
                      .setPermission("sample:read")
                      .setTenantId(value(request, "tenantId"))
                      .setSubject("A notice from the sample")
                      .setBody(value(request, "text"))
                      .build());
      return PluginApi.json(
          200, "{\"sent\":%d,\"failed\":%d}".formatted(sent.getSent(), sent.getFailed()));
    } catch (StatusRuntimeException e) {
      return problem(409, e.getStatus().getDescription());
    }
  }

  private CheckResponse check(CheckRequest request) {
    faults.apply();
    if (faults.wrongAnswers) {
      return CheckResponse.newBuilder().setDecisionValue(99).build();
    }
    return request.getContent().getValue().toStringUtf8().contains(FORBIDDEN)
        ? PluginChecks.refuse("SAMPLE_REFUSED", "The sample refuses this name")
        : PluginChecks.allow();
  }

  private static String json(Items.Item item) {
    return "{\"id\":%s,\"text\":%s}".formatted(quoted(item.id()), quoted(item.text()));
  }

  private static ApiResponse problem(int status, String message) {
    return PluginApi.json(status, "{\"message\":" + quoted(message) + "}");
  }

  /** A real plugin uses a JSON library. This one shows that none is needed. */
  static String value(ApiRequest request, String field) {
    Matcher found =
        Pattern.compile("\"" + field + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            .matcher(request.getBody().toStringUtf8());
    return found.find() ? found.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : "";
  }

  static String quoted(String text) {
    StringBuilder json = new StringBuilder("\"");
    for (char c : (text == null ? "" : text).toCharArray()) {
      if (c == '"' || c == '\\') {
        json.append('\\').append(c);
      } else if (c < ' ') {
        json.append("\\u%04x".formatted((int) c));
      } else {
        json.append(c);
      }
    }
    return json.append('"').toString();
  }

  @Override
  public void close() {
    plugin.close();
  }
}
