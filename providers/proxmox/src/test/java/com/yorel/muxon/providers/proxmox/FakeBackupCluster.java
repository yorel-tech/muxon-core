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
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.ObjectMapper;

/** A Proxmox cluster that remembers its VMs, backups and backup jobs. Its tasks end at once. */
final class FakeBackupCluster implements AutoCloseable {

  static final long NOW = 1_798_730_000L;

  final Map<Integer, Map<String, Object>> configs = new TreeMap<>();
  final Map<Integer, List<Map<String, Object>>> snapshots = new TreeMap<>();
  final Map<Integer, List<Map<String, Object>>> rules = new TreeMap<>();
  final Map<String, Map<String, Object>> jobs = new LinkedHashMap<>();
  final List<Map<String, Object>> storages = new ArrayList<>();
  final Map<String, List<String>> activeOn = new LinkedHashMap<>();
  final Map<String, Map<String, Object>> backups = new LinkedHashMap<>();
  final Map<String, String> backupConfigs = new LinkedHashMap<>();
  final Map<String, Object> permissions = new LinkedHashMap<>();
  final Map<String, Map<String, Object>> times = new LinkedHashMap<>();
  final List<Map<String, Object>> tasks = new ArrayList<>();
  final Map<String, List<String>> logs = new LinkedHashMap<>();
  final List<String> requests = new ArrayList<>();

  /** The exit status of the next tasks, by type. */
  final Map<String, String> exits = new LinkedHashMap<>();

  String running = "";
  private final HttpServer server;
  private final ObjectMapper json = new ObjectMapper();

  FakeBackupCluster() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api2/json", this::handle);
    server.start();
    for (String node : List.of("pve1", "pve2")) {
      times.put(node, new LinkedHashMap<>(Map.of("time", NOW, "timezone", "Asia/Kolkata")));
    }
  }

  ProxmoxBackups connect() {
    return new ProxmoxBackups(
        new ProxmoxApiClient(url(), Map.of("apiToken", "root@pam!t=secret")), url(), d -> {});
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void storage(String name, String type, List<String> nodes, Map<String, Object> settings) {
    Map<String, Object> storage = new LinkedHashMap<>(settings);
    storage.put("storage", name);
    storage.put("type", type);
    storage.putIfAbsent("content", "images,backup");
    storages.add(storage);
    activeOn.put(name, nodes);
  }

  void backup(String volume, int vmid, long time, String config) {
    Map<String, Object> backup = new LinkedHashMap<>();
    backup.put("volid", volume);
    backup.put("vmid", vmid);
    backup.put("ctime", time);
    backup.put("size", 1024);
    backups.put(volume, backup);
    backupConfigs.put(volume, config);
  }

  long count(String start) {
    return requests.stream().filter(request -> request.startsWith(start)).count();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private synchronized void handle(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getRawPath().substring("/api2/json".length());
    Map<String, String> params = parse(exchange.getRequestURI().getRawQuery());
    params.putAll(
        parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
    requests.add(method + " " + path);
    int status = 200;
    Map<String, Object> body = new LinkedHashMap<>();
    try {
      body.put("data", answer(method, path.split("/"), params));
    } catch (RuntimeException e) {
      status = 500;
      body.put("data", null);
      body.put("message", String.valueOf(e.getMessage()));
    }
    byte[] payload = json.writeValueAsBytes(body);
    exchange.sendResponseHeaders(status, payload.length);
    exchange.getResponseBody().write(payload);
    exchange.close();
  }

  private static Map<String, String> parse(String form) {
    Map<String, String> values = new LinkedHashMap<>();
    if (form != null && !form.isBlank()) {
      for (String pair : form.split("&")) {
        String[] parts = pair.split("=", 2);
        values.put(decode(parts[0]), decode(parts[1]));
      }
    }
    return values;
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }

  private Object answer(String method, String[] path, Map<String, String> params) {
    String request = method + " " + path[1];
    return switch (request) {
      case "GET nodes", "POST nodes", "PUT nodes", "DELETE nodes" ->
          path.length == 2
              ? times.keySet().stream()
                  .map(node -> Map.of("node", node, "status", "online"))
                  .toList()
              : node(method, path, params);
      case "GET storage" -> storages;
      case "GET access" -> permissions;
      default -> cluster(method, path, params);
    };
  }

  private Object cluster(String method, String[] path, Map<String, String> params) {
    if (path[2].equals("resources")) {
      return configs.keySet().stream()
          .map(vmid -> Map.of("type", "qemu", "vmid", vmid, "node", "pve1"))
          .toList();
    }
    if (path[2].equals("nextid")) {
      int next = 100;
      while (configs.containsKey(next)) {
        next++;
      }
      return String.valueOf(next);
    }
    if (method.equals("GET")) {
      return List.copyOf(jobs.values());
    }
    if (method.equals("DELETE")) {
      jobs.remove(path[3]);
      return null;
    }
    Map<String, Object> job =
        jobs.computeIfAbsent(
            path.length > 3 ? path[3] : params.get("id"), id -> new LinkedHashMap<>());
    change(job, params);
    if (path.length > 3) {
      job.put("id", path[3]);
    }
    return null;
  }

  private static void change(Map<String, Object> target, Map<String, String> params) {
    for (String key : params.getOrDefault("delete", "").split(",")) {
      target.remove(key);
    }
    params.forEach(
        (key, value) -> {
          if (!key.equals("delete")) {
            target.put(key, value);
          }
        });
  }

  private Object node(String method, String[] path, Map<String, String> params) {
    String node = path[2];
    return switch (path[3]) {
      case "time" -> times.get(node);
      case "tasks" -> tasks(path, params);
      case "vzdump" ->
          path.length > 4 ? backupConfigs.get(params.get("volume")) : vzdump(node, params);
      case "storage" -> storage(method, node, path, params);
      default ->
          path.length == 4
              ? restore(node, params)
              : vm(method, node, Integer.parseInt(path[4]), path, params);
    };
  }

  private Object tasks(String[] path, Map<String, String> params) {
    if (path.length == 4) {
      return tasks.stream()
          .filter(task -> task.get("node").equals(path[2]))
          .filter(task -> task.get("type").equals(params.get("typefilter")))
          .filter(task -> !params.containsKey("vmid") || task.get("id").equals(params.get("vmid")))
          .filter(task -> !params.containsKey("errors") || !"OK".equals(task.get("status")))
          .toList();
    }
    String upid = decode(path[4]);
    if (path[5].equals("log")) {
      List<String> lines = logs.getOrDefault(upid, List.of());
      return lines.stream().map(line -> Map.of("n", 1, "t", line)).toList();
    }
    return tasks.stream()
        .filter(task -> task.get("upid").equals(upid))
        .map(task -> Map.of("status", "stopped", "exitstatus", task.get("status")))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("no such task"));
  }

  String task(String node, String type, String id) {
    String upid = "UPID:" + node + ":" + tasks.size() + ":" + type + ":" + id + ":";
    String exit = exits.getOrDefault(type, "OK");
    tasks.add(
        Map.of(
            "upid", upid, "node", node, "type", type, "id", id, "starttime", NOW, "status", exit));
    if (!exit.equals("OK")) {
      logs.put(
          upid, List.of("INFO: starting", "ERROR: Backup of VM " + id + " failed - no space left"));
    }
    return upid;
  }

  private Object vzdump(String node, Map<String, String> params) {
    String vmid = params.get("vmid");
    String upid = task(node, "vzdump", vmid);
    if (!exits.containsKey("vzdump")) {
      String volume = params.get("storage") + ":backup/vzdump-qemu-" + vmid + "-made.vma.zst";
      backup(volume, Integer.parseInt(vmid), NOW + 60, "name: made");
      backups.get(volume).put("notes", params.get("notes-template"));
      backups.get(volume).put("protected", Integer.valueOf(params.get("protected")));
    }
    return upid;
  }

  private Object storage(String method, String node, String[] path, Map<String, String> params) {
    if (path.length == 4) {
      return activeOn.entrySet().stream()
          .filter(storage -> storage.getValue().contains(node))
          .map(
              storage ->
                  Map.of("storage", storage.getKey(), "active", 1, "total", 2000, "avail", 1500))
          .toList();
    }
    if (method.equals("GET")) {
      return backups.values().stream()
          .filter(backup -> backup.get("volid").toString().startsWith(path[4] + ":"))
          .filter(
              backup ->
                  !params.containsKey("vmid")
                      || backup.get("vmid").toString().equals(params.get("vmid")))
          .toList();
    }
    String volume = decode(path[6]);
    if (method.equals("PUT")) {
      backups.get(volume).put("protected", Integer.valueOf(params.get("protected")));
      return null;
    }
    if (Integer.valueOf(1).equals(backups.get(volume).get("protected"))) {
      throw new IllegalStateException("volume is protected");
    }
    backups.remove(volume);
    return task(node, "imgdel", volume);
  }

  private Object restore(String node, Map<String, String> params) {
    int vmid = Integer.parseInt(params.get("vmid"));
    if (configs.containsKey(vmid) && !"1".equals(params.get("force"))) {
      throw new IllegalStateException("VM " + vmid + " already exists");
    }
    Map<String, Object> config = new LinkedHashMap<>();
    for (String line : backupConfigs.get(params.get("archive")).split("\n")) {
      if (line.contains(": ")) {
        config.put(line.split(": ", 2)[0], line.split(": ", 2)[1]);
      }
    }
    detachDisksThatTheBackupLacks(configs.getOrDefault(vmid, Map.of()), config);
    configs.put(vmid, config);
    rules.put(vmid, new ArrayList<>(List.of(rule("from the backup", 0))));
    return task(node, "qmrestore", params.get("vmid"));
  }

  /** As seen on Proxmox 9.2.2: such a disk is kept as {@code unusedN}. */
  private static void detachDisksThatTheBackupLacks(
      Map<String, Object> before, Map<String, Object> after) {
    int unused = 0;
    for (Map.Entry<String, Object> entry : before.entrySet()) {
      String key = entry.getKey();
      if (key.startsWith("unused") || key.startsWith("scsi") && !after.containsKey(key)) {
        after.put("unused" + unused++, entry.getValue().toString().split(",")[0]);
      }
    }
  }

  static Map<String, Object> rule(String comment, int pos) {
    return new LinkedHashMap<>(
        Map.of("type", "in", "action", "ACCEPT", "comment", comment, "pos", pos));
  }

  private Object vm(
      String method, String node, int vmid, String[] path, Map<String, String> params) {
    if (path.length == 5) {
      configs.remove(vmid);
      return task(node, "qmdestroy", String.valueOf(vmid));
    }
    List<Map<String, Object>> vmRules = rules.computeIfAbsent(vmid, id -> new ArrayList<>());
    switch (path[5]) {
      case "status":
        return Map.of("status", running.equals(String.valueOf(vmid)) ? "running" : "stopped");
      case "snapshot":
        List<Map<String, Object>> all = snapshots.getOrDefault(vmid, new ArrayList<>());
        if (method.equals("GET")) {
          return all;
        }
        all.removeIf(snapshot -> snapshot.get("name").equals(path[6]));
        return task(node, "qmdelsnapshot", String.valueOf(vmid));
      case "firewall":
        if (method.equals("POST")) {
          vmRules.addFirst(new LinkedHashMap<>(params));
        } else if (method.equals("DELETE")) {
          vmRules.remove(Integer.parseInt(path[7]));
        }
        for (int i = 0; i < vmRules.size(); i++) {
          vmRules.get(i).put("pos", i);
        }
        return vmRules;
      default:
        if (method.equals("GET")) {
          return configs.get(vmid);
        }
        change(configs.get(vmid), params);
        return null;
    }
  }
}
