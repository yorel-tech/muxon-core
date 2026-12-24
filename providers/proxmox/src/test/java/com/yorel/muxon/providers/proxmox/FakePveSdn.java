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
package com.yorel.muxon.providers.proxmox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.ObjectMapper;

/**
 * A small Proxmox VE cluster with one SDN zone, for tests of the SDN client.
 *
 * <p>Paths, required parameters, section ids, error texts and the difference between pending and
 * applied objects follow the answers of a real Proxmox VE 9.1 cluster. Unknown paths and parameters
 * are refused, as Proxmox does.
 */
final class FakePveSdn implements AutoCloseable {

  static final String ZONE = "mxtest";
  private static final String UPID = "UPID:pve1:0001:2:3:reloadnetworkall::root@pam:";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private record Failure(int status, String message) {}

  final Map<String, Map<String, Object>> vnets = new TreeMap<>();

  /** Subnets by section id, because Proxmox allows each CIDR only once per zone. */
  final Map<String, Map<String, Object>> subnets = new TreeMap<>();

  final List<String> requests = new CopyOnWriteArrayList<>();
  final List<String> nodes = List.of("pve1", "pve2");

  /** Nodes that keep their old configuration when the cluster applies a change. */
  final List<String> stuckNodes = new CopyOnWriteArrayList<>();

  /** Runs before the next VNet is stored, to act as a concurrent writer. */
  Runnable beforeNextVnet;

  private final String zoneType;
  private final HttpServer server;
  private final Map<String, Collection<String>> applied = new TreeMap<>();

  FakePveSdn(String zoneType) {
    this.zoneType = zoneType;
    nodes.forEach(node -> applied.put(node, List.of()));
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.createContext("/api2/json", this::handle);
    server.start();
  }

  String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void addVnet(String vnet, Integer tag, String alias) {
    Map<String, Object> row = new TreeMap<>(Map.of("vnet", vnet, "zone", ZONE, "type", "vnet"));
    if (tag != null) {
      row.put("tag", tag);
    }
    if (alias != null) {
      row.put("alias", alias);
    }
    vnets.put(vnet, row);
  }

  Collection<String> appliedOn(String node) {
    return applied.get(node);
  }

  long count(String request) {
    return requests.stream().filter(request::equals).count();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private synchronized void handle(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath().substring("/api2/json".length());
    String method = exchange.getRequestMethod();
    requests.add(method + " " + path);
    Map<String, List<String>> form =
        form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    Object answer = answer(method, path.substring(1).split("/"), form);
    Map<String, Object> body = new TreeMap<>();
    int status = 200;
    if (answer instanceof Failure failure) {
      status = failure.status();
      body.put("message", failure.message());
    }
    body.put("data", answer instanceof Failure ? null : answer);
    byte[] bytes = MAPPER.writeValueAsBytes(body);
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private Object answer(String method, String[] path, Map<String, List<String>> form) {
    String route = method + " " + String.join("/", path);
    if (route.equals("GET cluster/sdn/zones")) {
      return List.of(Map.of("zone", ZONE, "type", zoneType));
    }
    if (route.equals("GET nodes")) {
      return nodes.stream().map(node -> Map.of("node", node, "status", "online")).toList();
    }
    if (route.equals("PUT cluster/sdn")) {
      nodes.stream()
          .filter(node -> !stuckNodes.contains(node))
          .forEach(node -> applied.put(node, List.copyOf(vnets.keySet())));
      return UPID;
    }
    if (path[0].equals("nodes") && path[2].equals("tasks")) {
      return Map.of("status", "stopped", "exitstatus", "OK");
    }
    if (path[0].equals("nodes") && path[path.length - 1].equals("content")) {
      return applied.get(path[1]).stream()
          .map(
              vnet ->
                  stuckNodes.contains(path[1])
                      ? Map.of("vnet", vnet, "status", "pending", "statusmsg", "is too old")
                      : Map.of("vnet", vnet, "status", "available"))
          .toList();
    }
    if (String.join("/", path).startsWith("cluster/sdn/vnets")) {
      return path.length <= 4
          ? vnet(method, path.length == 4 ? path[3] : null, form)
          : subnet(method, path[3], path.length == 6 ? path[5] : null, form);
    }
    return new Failure(
        501, "Method '" + method + " /" + String.join("/", path) + "' not implemented");
  }

  private Object vnet(String method, String name, Map<String, List<String>> form) {
    if (method.equals("GET")) {
      return List.copyOf(vnets.values());
    }
    if (method.equals("DELETE")) {
      return vnets.remove(name) == null ? missing(name) : null;
    }
    if (method.equals("POST") && beforeNextVnet != null) {
      Runnable action = beforeNextVnet;
      beforeNextVnet = null;
      action.run();
    }
    String id = method.equals("POST") ? form.get("vnet").get(0) : name;
    String prefix = "create sdn vnet object failed: ";
    if (method.equals("POST") && vnets.containsKey(id)) {
      return new Failure(500, prefix + "sdn vnet object ID '" + id + "' already defined");
    }
    if (method.equals("PUT") && !vnets.containsKey(id)) {
      return missing(id);
    }
    Integer tag = form.containsKey("tag") ? Integer.valueOf(form.get("tag").get(0)) : null;
    String wrong = prefix + "400 Parameter verification failed.\ntag: ";
    if (tag == null && !zoneType.equals("simple")) {
      return new Failure(500, wrong + "missing " + zoneType + " tag\n");
    }
    for (Map<String, Object> other : vnets.values()) {
      if (tag != null && tag.equals(other.get("tag")) && !id.equals(other.get("vnet"))) {
        return new Failure(
            500, wrong + "vxlan tag " + tag + " already exist in vnet " + other.get("vnet") + "\n");
      }
    }
    addVnet(id, tag, form.get("alias").get(0));
    vnets.get(id).put("zone", form.get("zone").get(0));
    return null;
  }

  private Object subnet(String method, String vnet, String id, Map<String, List<String>> form) {
    if (!vnets.containsKey(vnet)) {
      return missing(vnet);
    }
    if (method.equals("GET")) {
      return subnets.values().stream().filter(row -> vnet.equals(row.get("vnet"))).toList();
    }
    if (method.equals("DELETE")) {
      subnets.remove(id);
      return null;
    }
    for (String key : form.keySet()) {
      if (!List.of("subnet", "type", "gateway", "snat", "dhcp-range", "dhcp-dns-server")
          .contains(key)) {
        return new Failure(400, "Parameter verification failed.\n" + key + ": not defined");
      }
    }
    if (method.equals("POST") && !form.containsKey("type")) {
      return new Failure(400, "Parameter verification failed.\ntype: property is missing");
    }
    List<Map<String, String>> ranges = new ArrayList<>();
    for (String range : form.getOrDefault("dhcp-range", List.of())) {
      Map<String, String> parsed = new TreeMap<>();
      for (String part : range.split(",")) {
        if (!part.contains("=")) {
          return new Failure(400, "Parameter verification failed.\ndhcp-range[0]: invalid format");
        }
        parsed.put(part.split("=")[0], part.split("=")[1]);
      }
      ranges.add(parsed);
    }
    String cidr =
        method.equals("POST")
            ? form.get("subnet").get(0)
            : String.valueOf(subnets.get(id).get("cidr"));
    String section = ZONE + "-" + cidr.replace('/', '-');
    if (method.equals("POST") && subnets.containsKey(section)) {
      return new Failure(
          500,
          "create sdn subnet object failed: sdn subnet object ID '"
              + section
              + "' already defined");
    }
    Map<String, Object> row = new TreeMap<>();
    row.put("vnet", vnet);
    row.put("zone", ZONE);
    row.put("cidr", cidr);
    row.put("subnet", section);
    row.put("dhcp-range", ranges);
    form.forEach(
        (key, values) -> {
          if (List.of("gateway", "dhcp-dns-server").contains(key)) {
            row.put(key, values.get(0));
          }
        });
    row.put("snat", Integer.valueOf(form.getOrDefault("snat", List.of("0")).get(0)));
    subnets.put(section, row);
    return null;
  }

  private static Failure missing(String vnet) {
    return new Failure(500, "sdn vnet '" + vnet + "' does not exist");
  }

  private static Map<String, List<String>> form(String body) {
    Map<String, List<String>> form = new TreeMap<>();
    for (String pair : body.split("&")) {
      if (pair.contains("=")) {
        form.computeIfAbsent(
                URLDecoder.decode(pair.split("=")[0], StandardCharsets.UTF_8),
                key -> new ArrayList<>())
            .add(URLDecoder.decode(pair.split("=")[1], StandardCharsets.UTF_8));
      }
    }
    return form;
  }
}
