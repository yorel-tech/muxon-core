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

  /** The storage that every node can put backups on. */
  public static final String BACKUPS = "shared-backups";

  private static final long GIB = 1024L * 1024 * 1024;
  private static final char[] STORE_PASSWORD = "scale-test".toCharArray();
  private static final Pattern QEMU = Pattern.compile("/nodes/([^/]+)/qemu/(\\d+)(/.*)?");

  /**
   * @param createdBy the task that creates the VM. Until it ends, the VM is only a reserved number.
   */
  private record Vm(
      int vmid, String node, String name, String notes, String createdBy, boolean running) {
    Vm withNotes(String text) {
      return new Vm(vmid, node, name, text, createdBy, running);
    }

    Vm withPower(boolean on) {
      return new Vm(vmid, node, name, notes, createdBy, on);
    }
  }

  /**
   * @param error how the task ends when it does not end well, or null
   */
  private record Task(
      String upid, String node, String type, int vmid, long started, long ends, String error) {}

  /** A backup on the storage {@link #BACKUPS}. */
  public record StoredBackup(String volume, int vmid, long made, String notes) {}

  private record Answer(int status, Object data, String message) {
    Answer(int status, Object data) {
      this(status, data, null);
    }
  }

  private final ObjectMapper mapper = new ObjectMapper();
  private final Map<Integer, Vm> vms = new ConcurrentSkipListMap<>();
  private final Map<String, Task> tasks = new ConcurrentHashMap<>();

  /** Who started a task, when it was not Muxon. */
  private final Map<String, String> users = new ConcurrentHashMap<>();

  private final Map<String, StoredBackup> backups = new ConcurrentHashMap<>();

  /** The setting and the volume of a second disk, by VM number. */
  private final Map<Integer, Map<String, String>> addedDisks = new ConcurrentHashMap<>();

  /** What each VM was created with, by VM number. */
  private final Map<Integer, Map<String, String>> created = new ConcurrentHashMap<>();

  /** The CPU flags of the nodes that have others than usual. */
  private final Map<String, String> cpuFlags = new ConcurrentHashMap<>();

  /** The entries of each PCI mapping. */
  private final Map<Integer, Map<String, String>> tunings = new ConcurrentHashMap<>();

  private final Map<String, List<String>> pciMappings = new ConcurrentHashMap<>();

  /** The entries of each USB mapping, and those whose device is not plugged in. */
  private final Map<String, List<String>> usbMappings = new ConcurrentHashMap<>();

  private final Set<String> unplugged = ConcurrentHashMap.newKeySet();

  /** The entries {@code hostpciN} and {@code usbN} of each VM. */
  private final Map<Integer, Map<String, String>> passedThrough = new ConcurrentHashMap<>();

  private final Set<Integer> beingBackedUp = ConcurrentHashMap.newKeySet();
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

  /** Where the running moves go, by their task. */
  private final Map<String, String> moveTargets = new ConcurrentHashMap<>();

  private final List<Map<String, String>> moves = new CopyOnWriteArrayList<>();
  private final Set<Integer> withLocalIso = ConcurrentHashMap.newKeySet();
  private volatile Duration moveTime = Duration.ofMillis(300);
  private volatile String moveError;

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

  public List<StoredBackup> backups() {
    return List.copyOf(backups.values());
  }

  /** From now on, or no longer, a scheduled backup of the VM runs, which locks it. */
  public void backUpForever(int vmid, boolean runs) {
    if (runs) {
      beingBackedUp.add(vmid);
    } else {
      beingBackedUp.remove(vmid);
    }
  }

  /** Gives the VM a second disk, which its earlier backups do not have. */
  public void addDisk(int vmid, String volume) {
    addedDisks.put(vmid, Map.of("scsi1", volume));
  }

  /** The second disk of the VM, attached or not. */
  public Map<String, String> addedDisk(int vmid) {
    return addedDisks.getOrDefault(vmid, Map.of());
  }

  /** What the VM with this name was created with. */
  public Map<String, String> createdWith(String name) {
    return vms.values().stream()
        .filter(vm -> vm.name().equals(name) || vm.name().startsWith(name + "-"))
        .findFirst()
        .map(vm -> created.getOrDefault(vm.vmid(), Map.of()))
        .orElseThrow();
  }

  public void setCpuFlags(String node, String flags) {
    cpuFlags.put(node, flags);
  }

  /** Adds a device of this node to a PCI resource mapping. */
  public void mapPciDevice(String mapping, String node, String address) {
    pciMappings
        .computeIfAbsent(mapping, key -> new java.util.concurrent.CopyOnWriteArrayList<>())
        .add("id=10de:26b9,node=" + node + ",path=" + address);
  }

  /** Removes a PCI resource mapping. */
  public void unmapPciDevices(String mapping) {
    pciMappings.remove(mapping);
  }

  /** Adds a USB resource mapping, or a node to one. Its device is plugged in. */
  public void mapUsbDevice(String mapping, String node, String port) {
    usbMappings
        .computeIfAbsent(mapping, id -> new CopyOnWriteArrayList<>())
        .add("id=0529:0001,node=" + node + ",path=" + port);
  }

  public void unplugUsbDevice(String mapping) {
    unplugged.add(mapping);
  }

  public void plugUsbDevice(String mapping) {
    unplugged.remove(mapping);
  }

  /** The devices that are passed through to a VM now, by their name in its configuration. */
  public Map<String, String> devicesOf(String externalId) {
    return Map.copyOf(passedThrough.getOrDefault(Integer.valueOf(externalId), Map.of()));
  }

  /** Moves a VM as an administrator of Proxmox can. */
  public void move(String externalId, String node) {
    vms.computeIfPresent(
        Integer.parseInt(externalId),
        (vmid, vm) -> new Vm(vmid, node, vm.name(), vm.notes(), vm.createdBy(), vm.running()));
  }

  /** Moves a VM as this user of Proxmox, who leaves a trace in the log. */
  public void move(String externalId, String node, String user) {
    int vmid = Integer.parseInt(externalId);
    String upid = task(nodeOf(externalId), "qmigrate", vmid, null, Duration.ZERO);
    users.put(upid, user);
    move(externalId, node);
  }

  /** The tags and notes of a VM. */
  public Map<String, String> settingsOf(String externalId) {
    return settings(vms.get(Integer.parseInt(externalId)));
  }

  /** Writes notes and tags on a VM as somebody does who uses Proxmox. */
  public void describe(String externalId, String notes, String tags) {
    vms.computeIfPresent(Integer.valueOf(externalId), (vmid, vm) -> vm.withNotes(notes));
    tunings.put(Integer.valueOf(externalId), new HashMap<>(Map.of("tags", tags)));
  }

  /**
   * From now on, moves take this long and end with this error.
   *
   * @param error or null when they work
   */
  public void letMoves(Duration take, String error) {
    moveTime = take;
    moveError = error;
  }

  /** The options of every move that Muxon has asked for. */
  public List<Map<String, String>> moves() {
    return List.copyOf(moves);
  }

  /** Puts an ISO that only its node has into the VM. */
  public void attachLocalIso(String externalId) {
    withLocalIso.add(Integer.parseInt(externalId));
  }

  /** The node of a VM. */
  public String nodeOf(String externalId) {
    return vms.get(Integer.parseInt(externalId)).node();
  }

  public boolean isRunning(String externalId) {
    return vms.get(Integer.parseInt(externalId)).running();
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

  /** Puts VMs on their new node once the task of their move has ended well. */
  private synchronized void finishMoves() {
    moveTargets
        .entrySet()
        .removeIf(
            move -> {
              Task task = tasks.get(move.getKey());
              if (isRunning(task)) {
                return false;
              }
              if (task.error() == null) {
                move(String.valueOf(task.vmid()), move.getValue());
              }
              return true;
            });
  }

  private boolean isBeingMoved(int vmid) {
    return moveTargets.keySet().stream().anyMatch(task -> tasks.get(task).vmid() == vmid);
  }

  private Answer migrate(Vm vm, Map<String, String> form) {
    String upid =
        task(
            vm.node(),
            "qmigrate",
            vm.vmid(),
            moveError == null ? null : "migration aborted",
            moveTime);
    Map<String, String> move = new HashMap<>(form);
    move.put("vmid", String.valueOf(vm.vmid()));
    moves.add(move);
    moveTargets.put(upid, form.get("target"));
    return ok(upid);
  }

  private static boolean isMappedOn(List<String> entries, String node) {
    return entries.stream().anyMatch(entry -> entry.contains("node=" + node + ","));
  }

  private Map<String, Object> migrateCheck(Vm vm) {
    List<String> mappings =
        passedThrough.getOrDefault(vm.vmid(), Map.of()).values().stream()
            .filter(device -> device.startsWith("mapping="))
            .map(device -> device.substring("mapping=".length()).split(",")[0])
            .toList();
    Map<String, Object> notAllowed = new HashMap<>();
    for (String node : NODES) {
      List<String> missing =
          mappings.stream()
              .filter(usbMappings::containsKey)
              .filter(mapping -> !isMappedOn(usbMappings.get(mapping), node))
              .toList();
      if (!missing.isEmpty()) {
        notAllowed.put(node, Map.of("unavailable-resources", missing));
      }
    }
    List<Map<String, Object>> disks = new ArrayList<>();
    disks.add(Map.of("volid", "local-lvm:vm-" + vm.vmid() + "-disk-0", "size", GIB));
    if (withLocalIso.contains(vm.vmid())) {
      disks.add(Map.of("volid", "local:iso/tools.iso", "size", GIB, "cdrom", 1));
    }
    return Map.of(
        "running",
        vm.running() ? 1 : 0,
        "allowed_nodes",
        NODES,
        "not_allowed_nodes",
        notAllowed,
        "local_disks",
        disks,
        "local_resources",
        List.of(),
        "mapped-resources",
        mappings);
  }

  /** Half of the memory is copied after half of the time. */
  private List<Map<String, Object>> taskLog(String upid, String start) {
    Task task = tasks.get(upid);
    if (task == null || !task.type().equals("qmigrate")) {
      return List.of();
    }
    List<String> lines = new ArrayList<>();
    lines.add("migration active, transferred 512.0 MiB of 1.0 GiB VM-state, 100.0 MiB/s");
    if (!isRunning(task) && task.error() != null) {
      lines.add("ERROR: " + (moveError == null ? task.error() : moveError));
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    for (int i = start == null ? 0 : Integer.parseInt(start); i < lines.size(); i++) {
      rows.add(Map.of("n", i + 1, "t", lines.get(i)));
    }
    return rows;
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
    finishMoves();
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
      return vmAnswer(method, Integer.parseInt(qemu.group(2)), qemu.group(3), path, form);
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
      if (form.containsKey("archive")) {
        return restore(parts[2], vmid, form);
      }
      String task = task(parts[2], "qmcreate", vmid);
      Vm previous = vms.putIfAbsent(vmid, new Vm(vmid, parts[2], name, notes, task, false));
      if (previous == null) {
        Map<String, String> options = new HashMap<>(query);
        options.putAll(form);
        created.put(vmid, options);
        passedThrough.put(vmid, devicesIn(options));
      }
      return previous == null
          ? ok(task)
          : new Answer(
              500, null, "VM " + vmid + " already exists on node '" + previous.node() + "'");
    }
    if (method.equals("POST") && path.matches("/nodes/[^/]+/vzdump")) {
      int vmid = Integer.parseInt(form.get("vmid"));
      long made = System.currentTimeMillis() / 1000;
      String volume = BACKUPS + ":backup/vzdump-qemu-" + vmid + "-" + nextTask.get() + ".vma.zst";
      backups.put(
          volume, new StoredBackup(volume, vmid, made, form.getOrDefault("notes-template", "")));
      return ok(task(parts[2], "vzdump", vmid));
    }
    if (path.matches("/nodes/[^/]+/storage/" + BACKUPS + "/content/.+")) {
      String volume = path.substring(path.indexOf("/content/") + "/content/".length());
      if (method.equals("DELETE")) {
        backups.remove(volume);
        deletedVolumes.add(volume);
      }
      return ok(null);
    }
    if (method.equals("DELETE") && path.matches("/nodes/[^/]+/storage/[^/]+/content/.+")) {
      deletedVolumes.add(path.substring(path.indexOf("/content/") + "/content/".length()));
      return ok(null);
    }
    if (method.equals("DELETE") && path.matches("/nodes/[^/]+/tasks/[^/]+")) {
      tasks.computeIfPresent(
          parts[4],
          (upid, task) ->
              isRunning(task)
                  ? new Task(
                      upid,
                      task.node(),
                      task.type(),
                      task.vmid(),
                      task.started(),
                      System.nanoTime(),
                      "interrupted by signal")
                  : task);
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
      if (path.matches("/nodes/[^/]+/time")) {
        // Tasks here start at a number and not at a time.
        return ok(Map.of("time", nextTask.get() + 1, "timezone", "UTC"));
      }
      if (path.matches("/nodes/[^/]+/tasks/[^/]+/log")) {
        return ok(taskLog(parts[4], query.get("start")));
      }
      if (path.matches("/nodes/[^/]+/storage/" + BACKUPS + "/content")) {
        return ok(
            backups.values().stream()
                .filter(
                    backup ->
                        !query.containsKey("vmid")
                            || query.get("vmid").equals(String.valueOf(backup.vmid())))
                .<Map<String, Object>>map(
                    backup ->
                        Map.of(
                            "volid", backup.volume(),
                            "vmid", backup.vmid(),
                            "ctime", backup.made(),
                            "size", GIB,
                            "content", "backup",
                            "notes", backup.notes()))
                .toList());
      }
      if (path.matches("/nodes/[^/]+/status")) {
        return ok(
            Map.of(
                "cpuinfo",
                Map.of(
                    "sockets",
                    2,
                    "model",
                    "AMD EPYC 9354 32-Core Processor",
                    "flags",
                    cpuFlags.getOrDefault(parts[2], "fpu sse4_2 avx2"))));
      }
      if (path.matches("/nodes/[^/]+/capabilities/qemu/cpu")) {
        return ok(List.of(Map.of("name", "host"), Map.of("name", "x86-64-v3")));
      }
      if (path.matches("/nodes/[^/]+/storage")) {
        return ok(
            "backup".equals(query.get("content"))
                ? List.of(storage(BACKUPS, "nfs", "backup"))
                : storages());
      }
      switch (path) {
        case "/storage":
          return ok(storages());
        case "/cluster/mapping/pci":
          return ok(
              pciMappings.entrySet().stream()
                  .map(entry -> Map.of("id", entry.getKey(), "map", entry.getValue()))
                  .toList());
        case "/cluster/mapping/usb":
          return ok(
              usbMappings.entrySet().stream()
                  .map(entry -> usbMapping(entry.getKey(), entry.getValue(), query))
                  .toList());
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

  /** Only says whether the device is plugged in when it is asked about a node. */
  private Map<String, Object> usbMapping(
      String id, List<String> entries, Map<String, String> query) {
    String node = query.get("check-node");
    boolean missing = node != null && isMappedOn(entries, node) && unplugged.contains(id);
    return Map.of(
        "id",
        id,
        "map",
        List.copyOf(entries),
        "errors",
        missing ? List.of(Map.of("severity", "error", "message", "not found")) : List.of());
  }

  /** Proxmox hands out the lowest free number and does not hold it for the caller. */
  private int lowestFreeVmid() {
    int vmid = 100;
    while (vms.containsKey(vmid)) {
      vmid++;
    }
    return vmid;
  }

  private Answer restore(String node, int vmid, Map<String, String> form) {
    StoredBackup backup = backups.get(form.get("archive"));
    Vm previous = vms.get(vmid);
    if (backup == null) {
      return new Answer(500, null, "volume '" + form.get("archive") + "' does not exist");
    }
    if (previous != null && !"1".equals(form.get("force"))) {
      return new Answer(500, null, "VM " + vmid + " already exists");
    }
    String task = task(node, "qmrestore", vmid);
    // Backups here have no second disk, and Proxmox then keeps it detached.
    addedDisks.computeIfPresent(vmid, (id, disk) -> Map.of("unused0", disk.get("scsi1")));
    vms.put(vmid, new Vm(vmid, node, "from-backup", "", task, false));
    return ok(task);
  }

  private Answer vmAnswer(
      String method, int vmid, String rest, String path, Map<String, String> form) {
    Vm vm = vms.get(vmid);
    if (vm == null || !path.startsWith("/nodes/" + vm.node() + "/")) {
      return new Answer(500, null);
    }
    String action = method + " " + (rest == null ? "" : rest);
    if (beingBackedUp.contains(vmid) && !method.equals("GET")) {
      String locked = "VM " + vmid + " is locked (backup)";
      return action.startsWith("POST /status/")
          ? ok(task(vm.node(), "qm", vmid, locked))
          : new Answer(500, null, locked);
    }
    if (isBeingMoved(vmid) && !method.equals("GET")) {
      return new Answer(500, null, "VM " + vmid + " is locked (migrate)");
    }
    switch (action) {
      case "GET /migrate":
        return ok(migrateCheck(vm));
      case "POST /migrate":
        return migrate(vm, form);
      case "GET /snapshot", "GET /firewall/rules":
        return ok(List.of());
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
        return ok(isRunning(tasks.get(vm.createdBy())) ? Map.of("lock", "create") : settings(vm));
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
        tunings.put(vmid, tuned(tunings.getOrDefault(vmid, Map.of()), form));
        Map<String, String> devices =
            passedThrough.computeIfAbsent(vmid, id -> new ConcurrentHashMap<>());
        devices.putAll(devicesIn(form));
        List.of(form.getOrDefault("delete", "").split(",")).forEach(devices::remove);
        if ("unused0".equals(form.get("delete"))) {
          addedDisks.remove(vmid);
        }
        if (form.containsKey("name")) {
          vms.put(
              vmid,
              new Vm(
                  vmid,
                  vm.node(),
                  form.get("name"),
                  form.getOrDefault("description", ""),
                  vm.createdBy(),
                  vm.running()));
        }
        if (form.containsKey("description") && !form.containsKey("name")) {
          vms.put(vmid, vm.withNotes(form.get("description")));
        }
        return ok(null);
      case "GET /pending":
        return ok(List.of());
      case "POST /status/start":
        for (String mapping : unplugged) {
          if (passedThrough.getOrDefault(vmid, Map.of()).containsValue("mapping=" + mapping)) {
            return ok(
                task(
                    vm.node(),
                    "qmstart",
                    vmid,
                    "PCI/USB mapping invalid (hardware probably changed)"));
          }
        }
        vms.put(vmid, vm.withPower(true));
        return ok(task(vm.node(), "qmstart", vmid));
      case "POST /status/stop", "POST /status/shutdown":
        vms.put(vmid, vm.withPower(false));
        return ok(task(vm.node(), "qmstop", vmid));
      case "POST /status/reboot":
        return ok(task(vm.node(), "qmreboot", vmid));
      case "DELETE ":
        vms.remove(vmid);
        return ok(task(vm.node(), "qmdestroy", vmid));
      default:
        unknownRequests.add(method + " " + path);
        return new Answer(501, null);
    }
  }

  private Map<String, String> settings(Vm vm) {
    Map<String, String> settings = new HashMap<>(addedDisks.getOrDefault(vm.vmid(), Map.of()));
    settings.putAll(passedThrough.getOrDefault(vm.vmid(), Map.of()));
    if (withLocalIso.contains(vm.vmid())) {
      settings.put("ide2", "local:iso/tools.iso,media=cdrom");
    }
    settings.putAll(tunings.getOrDefault(vm.vmid(), Map.of()));
    settings.put("name", vm.name());
    settings.put("description", vm.notes());
    return settings;
  }

  private static Map<String, String> devicesIn(Map<String, String> options) {
    Map<String, String> devices = new ConcurrentHashMap<>(options);
    devices.keySet().removeIf(option -> !option.matches("(hostpci|usb)\\d+"));
    return devices;
  }

  private static Map<String, String> tuned(Map<String, String> before, Map<String, String> form) {
    Map<String, String> options = new HashMap<>(before);
    List.of(form.getOrDefault("delete", "").split(",")).forEach(options::remove);
    for (String option : List.of("cpuunits", "balloon", "tags")) {
      if (form.containsKey(option)) {
        options.put(option, form.get(option));
      }
    }
    return options;
  }

  /** The CPU weight and minimum memory of a VM, without those that it has by default. */
  public Map<String, String> tuningOf(String name) {
    return vms.values().stream()
        .filter(vm -> vm.name().startsWith(name))
        .findFirst()
        .map(vm -> tunings.getOrDefault(vm.vmid(), Map.of()))
        .orElseThrow();
  }

  private long number(Vm vm, String option, long otherwise) {
    String value = created.getOrDefault(vm.vmid(), Map.of()).get(option);
    return value == null ? otherwise : Long.parseLong(value);
  }

  private static Answer ok(Object data) {
    return new Answer(200, data);
  }

  private String task(String node, String type, int vmid) {
    return task(node, type, vmid, null);
  }

  private String task(String node, String type, int vmid, String error) {
    return task(node, type, vmid, error, taskTime);
  }

  private String task(String node, String type, int vmid, String error, Duration takes) {
    long number = nextTask.incrementAndGet();
    String upid =
        "UPID:%s:%08X:%08X:%08X:%s:%d:root@pam:".formatted(node, 1, 1, number, type, vmid);
    tasks.put(
        upid, new Task(upid, node, type, vmid, number, System.nanoTime() + takes.toNanos(), error));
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
            task ->
                Map.of(
                    "upid",
                    task.upid(),
                    "starttime",
                    task.started(),
                    "endtime",
                    System.currentTimeMillis() / 1000,
                    "status",
                    isRunning(task) ? "" : task.error() == null ? "OK" : task.error(),
                    "user",
                    users.getOrDefault(task.upid(), "root@pam"),
                    "type",
                    task.type()))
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
      status.put("exitstatus", task.error() == null ? "OK" : task.error());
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
    if (type == null) {
      for (String node : NODES) {
        for (String storage : List.of("local", "local-lvm")) {
          resources.add(
              Map.of(
                  "type",
                  "storage",
                  "node",
                  node,
                  "storage",
                  storage,
                  "maxdisk",
                  20000 * GIB,
                  "disk",
                  0));
        }
      }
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
                          vm.running() ? "running" : "stopped",
                          "maxcpu",
                          number(vm, "cores", 1),
                          "maxmem",
                          number(vm, "memory", 512) * 1024 * 1024)));
    }
    return resources;
  }
}
