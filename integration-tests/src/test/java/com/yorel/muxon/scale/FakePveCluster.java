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
package com.yorel.muxon.scale;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import tools.jackson.databind.ObjectMapper;

/**
 * A Proxmox cluster that only keeps records: it answers the API calls Muxon makes to list nodes and
 * storage and to create, start, stop and delete VMs, with no hypervisor behind them. It serves
 * HTTPS with a certificate of its own, which clients pin by its {@link #fingerprint()}.
 */
public final class FakePveCluster implements AutoCloseable {

  public static final List<String> NODES = List.of("pve1", "pve2", "pve3");
  private static final long GIB = 1024L * 1024 * 1024;
  private static final char[] STORE_PASSWORD = "scale-test".toCharArray();
  private static final Pattern QEMU = Pattern.compile("/nodes/([^/]+)/qemu/(\\d+)(/.*)?");

  /**
   * @param createdBy the task that creates the VM. Until it ends, the VM is only a reserved number.
   */
  private record Vm(
      int vmid, String node, String name, String notes, String createdBy, boolean running) {
    Vm withPower(boolean on) {
      return new Vm(vmid, node, name, notes, createdBy, on);
    }
  }

  private record Task(String upid, String node, String type, int vmid, long started, long ends) {}

  private record Answer(int status, Object data, String message) {
    Answer(int status, Object data) {
      this(status, data, null);
    }
  }

  private final ObjectMapper mapper = new ObjectMapper();
  private final Map<Integer, Vm> vms = new ConcurrentSkipListMap<>();
  private final Map<String, Task> tasks = new ConcurrentHashMap<>();
  private final Set<String> unknownRequests = ConcurrentHashMap.newKeySet();
  private final AtomicLong nextTask = new AtomicLong();
  private final ExecutorService executor = Executors.newFixedThreadPool(16);
  private final Duration taskTime;
  private volatile Consumer<String> beforeRequest = request -> {};
  private volatile Consumer<String> afterRequest = request -> {};
  private final HttpsServer server;
  private final String clusterName = "cluster-" + UUID.randomUUID();
  private final SSLContext tls;
  private final List<HttpsServer> listeners = new CopyOnWriteArrayList<>();
  private final String fingerprint;
  private final Set<String> deletedVolumes = ConcurrentHashMap.newKeySet();
  private volatile boolean agentsAnswer;

  public FakePveCluster(Duration taskTime) {
    this.taskTime = taskTime;
    try {
      KeyStore keys = selfSignedKeys();
      fingerprint =
          HexFormat.ofDelimiter(":")
              .withUpperCase()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(keys.getCertificate("pve").getEncoded()));
      KeyManagerFactory managers =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      managers.init(keys, STORE_PASSWORD);
      tls = SSLContext.getInstance("TLS");
      tls.init(managers.getKeyManagers(), null, null);
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException("Unable to start the fake Proxmox cluster", e);
    }
    server = listen();
  }

  private HttpsServer listen() {
    try {
      HttpsServer listener = HttpsServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
      listener.setHttpsConfigurator(new HttpsConfigurator(tls));
      listener.createContext("/api2/json", this::handle);
      listener.setExecutor(executor);
      listener.start();
      listeners.add(listener);
      return listener;
    } catch (IOException e) {
      throw new IllegalStateException("Unable to listen for the fake Proxmox cluster", e);
    }
  }

  /** Opens another address of this cluster, as each node has one, and returns its port. */
  public int openAnotherAddress() {
    return listen().getAddress().getPort();
  }

  /** Nothing answers at the first address any more. Its open requests are cut off. */
  public void closeFirstAddress() {
    server.stop(0);
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public String fingerprint() {
    return fingerprint;
  }

  /**
   * Calls these with {@code METHOD path} before each request takes effect, and after that but
   * before it is answered.
   */
  public void onRequest(Consumer<String> before, Consumer<String> after) {
    beforeRequest = before;
    afterRequest = after;
  }

  /** The names of all VMs. */
  public List<String> vmNames() {
    return vms.values().stream().map(Vm::name).sorted().toList();
  }

  /** Adds a VM that Muxon knows nothing about. */
  public void addForeignVm(int vmid, String node, String name) {
    String task = task(node, "qmcreate", vmid);
    vms.put(vmid, new Vm(vmid, node, name, "", task, false));
  }

  /** VMs on each node. */
  public Map<String, Long> vmsPerNode() {
    Map<String, Long> counts = new java.util.TreeMap<>();
    NODES.forEach(node -> counts.put(node, 0L));
    vms.values().forEach(vm -> counts.merge(vm.node(), 1L, Long::sum));
    return counts;
  }

  public long runningVms() {
    return vms.values().stream().filter(Vm::running).count();
  }

  /** Requests this cluster has no answer for, as {@code METHOD path}. */
  /** The most VMs that one node was creating at the same moment. */
  public long mostCreationsAtOncePerNode() {
    List<Task> creations =
        tasks.values().stream().filter(task -> task.type().equals("qmcreate")).toList();
    return creations.stream()
        .mapToLong(
            one ->
                creations.stream()
                    .filter(other -> other.node().equals(one.node()))
                    .filter(other -> begin(other) <= begin(one) && begin(one) < other.ends())
                    .count())
        .max()
        .orElse(0);
  }

  private long begin(Task task) {
    return task.ends() - taskTime.toNanos();
  }

  /** From now on, the guest agent answers in every VM. */
  public void startGuestAgents() {
    agentsAnswer = true;
  }

  /** Volumes that were deleted from a storage. */
  public Set<String> deletedVolumes() {
    return deletedVolumes;
  }

  public Set<String> unknownRequests() {
    return Set.copyOf(unknownRequests);
  }

  @Override
  public void close() {
    listeners.forEach(listener -> listener.stop(0));
    executor.shutdownNow();
  }

  private static KeyStore selfSignedKeys() throws IOException, GeneralSecurityException {
    Path directory = Files.createTempDirectory("fake-pve");
    Path store = directory.resolve("pve.p12");
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "pve",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-dname",
                "CN=host.testcontainers.internal",
                "-ext",
                "SAN=dns:host.testcontainers.internal,dns:localhost,ip:127.0.0.1",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                new String(STORE_PASSWORD))
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      if (keytool.waitFor() != 0) {
        throw new IOException("keytool could not create the certificate");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(store)) {
      keys.load(in, STORE_PASSWORD);
    }
    Files.delete(store);
    Files.delete(directory);
    return keys;
  }

  private void handle(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    // PVE4J ends some paths with a slash.
    String path =
        exchange.getRequestURI().getPath().substring("/api2/json".length()).replaceAll("/+$", "");
    String query = exchange.getRequestURI().getRawQuery();
    Map<String, String> form =
        parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    System.out.println("PVE " + method + " " + path);
    Answer answer;
    try {
      beforeRequest.accept(method + " " + path);
      answer = answer(method, path, parse(query), form);
      afterRequest.accept(method + " " + path);
    } catch (RuntimeException e) {
      unknownRequests.add(method + " " + path + " failed: " + e);
      answer = new Answer(500, null);
    }
    Map<String, Object> body = new HashMap<>();
    body.put("data", answer.data());
    if (answer.message() != null) {
      body.put("message", answer.message());
    }
    byte[] payload = mapper.writeValueAsBytes(body);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(answer.status(), payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }

  private static Map<String, String> parse(String encoded) {
    Map<String, String> values = new HashMap<>();
    if (encoded == null || encoded.isBlank() || encoded.startsWith("{")) {
      return values;
    }
    for (String pair : encoded.split("&")) {
      String[] parts = pair.split("=", 2);
      values.put(
          URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
          parts.length < 2 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
    }
    return values;
  }

  private Answer answer(
      String method, String path, Map<String, String> query, Map<String, String> form) {
    Matcher qemu = QEMU.matcher(path);
    if (qemu.matches()) {
      return vmAnswer(method, Integer.parseInt(qemu.group(2)), qemu.group(3), path);
    }
    if (method.equals("POST") && path.equals("/access/ticket")) {
      return ok(
          Map.of(
              "username", form.getOrDefault("username", "root@pam"),
              "ticket", "PVE:root@pam:scale",
              "CSRFPreventionToken", "scale"));
    }
    String[] parts = path.split("/");
    if (method.equals("POST") && path.matches("/nodes/[^/]+/qemu")) {
      int vmid = Integer.parseInt(form.getOrDefault("vmid", query.get("vmid")));
      String name = form.getOrDefault("name", query.getOrDefault("name", "vm-" + vmid));
      String notes = form.getOrDefault("description", query.getOrDefault("description", ""));
      String task = task(parts[2], "qmcreate", vmid);
      Vm previous = vms.putIfAbsent(vmid, new Vm(vmid, parts[2], name, notes, task, false));
      return previous == null
          ? ok(task)
          : new Answer(
              500, null, "VM " + vmid + " already exists on node '" + previous.node() + "'");
    }
    if (method.equals("DELETE") && path.matches("/nodes/[^/]+/storage/[^/]+/content/.+")) {
      deletedVolumes.add(path.substring(path.indexOf("/content/") + "/content/".length()));
      return ok(null);
    }
    if (method.equals("GET") && path.equals("/cluster/status")) {
      List<Map<String, Object>> rows = new ArrayList<>();
      rows.add(Map.of("type", "cluster", "name", clusterName));
      for (int i = 0; i < NODES.size(); i++) {
        rows.add(
            Map.of(
                "type",
                "node",
                "name",
                NODES.get(i),
                "ip",
                "10.0.0." + (i + 1),
                "online",
                1,
                "local",
                i == 0 ? 1 : 0));
      }
      return ok(rows);
    }
    if (method.equals("GET")) {
      if (path.matches("/nodes/[^/]+/tasks/[^/]+/status")) {
        return taskStatus(parts[2], parts[4]);
      }
      if (path.matches("/nodes/[^/]+/tasks")) {
        return ok(tasks(parts[2], query.get("typefilter"), query.get("vmid")));
      }
      if (path.matches("/nodes/[^/]+/status")) {
        return ok(Map.of("cpuinfo", Map.of("sockets", 2)));
      }
      if (path.matches("/nodes/[^/]+/storage")) {
        return ok(storages());
      }
      switch (path) {
        case "/cluster/nextid":
          return ok(String.valueOf(lowestFreeVmid()));
        case "/cluster/status":
          return ok(List.of(Map.of("type", "cluster", "name", "scale", "nodes", NODES.size())));
        case "/cluster/resources":
          return ok(resources(query.get("type")));
        case "/nodes":
          return ok(nodes());
        case "/version":
          return ok(Map.of("version", "9.0.0", "release", "9.0"));
        default:
          break;
      }
    }
    unknownRequests.add(method + " " + path);
    return new Answer(501, null);
  }

  /** Proxmox hands out the lowest free number and does not hold it for the caller. */
  private int lowestFreeVmid() {
    int vmid = 100;
    while (vms.containsKey(vmid)) {
      vmid++;
    }
    return vmid;
  }

  private Answer vmAnswer(String method, int vmid, String rest, String path) {
    Vm vm = vms.get(vmid);
    if (vm == null || !path.startsWith("/nodes/" + vm.node() + "/")) {
      return new Answer(500, null);
    }
    String action = method + " " + (rest == null ? "" : rest);
    switch (action) {
      case "GET /status/current", "GET /status":
        return ok(
            Map.of(
                "vmid",
                vmid,
                "name",
                vm.name(),
                "status",
                vm.running() ? "running" : "stopped",
                "uptime",
                vm.running() ? 1 : 0));
      case "GET /config":
        return ok(
            isRunning(tasks.get(vm.createdBy()))
                ? Map.of("lock", "create")
                : Map.of("name", vm.name(), "description", vm.notes()));
      case "GET /agent/network-get-interfaces":
        return agentsAnswer
            ? ok(
                Map.of(
                    "result",
                    List.of(Map.of("ip-addresses", List.of(Map.of("ip-address", "10.0.0.5"))))))
            : new Answer(500, null);
      case "GET /agent/get-host-name", "GET /agent/file-read":
        return new Answer(500, null);
      case "PUT /config", "POST /config":
        return ok(null);
      case "POST /status/start":
        vms.put(vmid, vm.withPower(true));
        return ok(task(vm.node(), "qmstart", vmid));
      case "POST /status/stop", "POST /status/shutdown":
        vms.put(vmid, vm.withPower(false));
        return ok(task(vm.node(), "qmstop", vmid));
      case "DELETE ":
        vms.remove(vmid);
        return ok(task(vm.node(), "qmdestroy", vmid));
      default:
        unknownRequests.add(method + " " + path);
        return new Answer(501, null);
    }
  }

  private static Answer ok(Object data) {
    return new Answer(200, data);
  }

  private String task(String node, String type, int vmid) {
    long number = nextTask.incrementAndGet();
    String upid =
        "UPID:%s:%08X:%08X:%08X:%s:%d:root@pam:".formatted(node, 1, 1, number, type, vmid);
    tasks.put(
        upid, new Task(upid, node, type, vmid, number, System.nanoTime() + taskTime.toNanos()));
    return upid;
  }

  private static boolean isRunning(Task task) {
    return System.nanoTime() < task.ends();
  }

  private List<Map<String, Object>> tasks(String node, String type, String vmid) {
    return tasks.values().stream()
        .filter(task -> task.node().equals(node) && task.type().equals(type))
        .filter(task -> String.valueOf(task.vmid()).equals(vmid))
        .<Map<String, Object>>map(
            task -> Map.of("upid", task.upid(), "starttime", task.started(), "type", task.type()))
        .toList();
  }

  private Answer taskStatus(String node, String upid) {
    Task task = tasks.get(upid);
    if (task == null) {
      return new Answer(500, null);
    }
    Map<String, Object> status = new HashMap<>();
    status.put("upid", upid);
    status.put("node", node);
    if (isRunning(task)) {
      status.put("status", "running");
    } else {
      status.put("status", "stopped");
      status.put("exitstatus", "OK");
    }
    return ok(status);
  }

  private static List<Map<String, Object>> nodes() {
    return NODES.stream()
        .<Map<String, Object>>map(
            node ->
                Map.of(
                    "node",
                    node,
                    "status",
                    "online",
                    "type",
                    "node",
                    "maxcpu",
                    128,
                    "maxmem",
                    1024 * GIB,
                    "maxdisk",
                    20000 * GIB))
        .toList();
  }

  private static List<Map<String, Object>> storages() {
    return List.of(
        storage("local", "dir", "images,import,iso"), storage("local-lvm", "lvmthin", "images"));
  }

  private static Map<String, Object> storage(String name, String type, String content) {
    return Map.of(
        "storage",
        name,
        "type",
        type,
        "content",
        content,
        "active",
        1,
        "enabled",
        1,
        "total",
        20000 * GIB,
        "used",
        0,
        "avail",
        20000 * GIB);
  }

  private List<Map<String, Object>> resources(String type) {
    List<Map<String, Object>> resources = new ArrayList<>();
    if (!"vm".equals(type)) {
      resources.addAll(nodes());
    }
    if (type == null || "vm".equals(type)) {
      vms.values()
          .forEach(
              vm ->
                  resources.add(
                      Map.of(
                          "type",
                          "qemu",
                          "id",
                          "qemu/" + vm.vmid(),
                          "vmid",
                          vm.vmid(),
                          "node",
                          vm.node(),
                          "name",
                          vm.name(),
                          "status",
                          vm.running() ? "running" : "stopped")));
    }
    return resources;
  }
}
