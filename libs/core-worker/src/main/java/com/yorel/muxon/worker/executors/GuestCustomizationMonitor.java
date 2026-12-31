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
package com.yorel.muxon.worker.executors;

import com.yorel.muxon.api.model.EntityType;
import com.yorel.muxon.customization.model.CustomizationPhase;
import com.yorel.muxon.customization.model.CustomizationStatus;
import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.spi.queue.EntityEventQueue;
import com.yorel.muxon.spi.queue.EntityEventQueue.EntityEventTypes;
import com.yorel.muxon.spi.work.ExclusiveWork;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Asynchronously polls the QEMU guest agent after a VM is started.
 *
 * <p>Lifecycle:
 *
 * <ol>
 *   <li>VM transitions to RUNNING → {@link #start} is called.
 *   <li>Polls every {@code pollInterval} seconds for up to {@code timeout}.
 *   <li>On agent contact: reads hostname + IPs, determines sub-phase from cloud-init status (Linux)
 *       or hostname-match heuristic (Windows).
 *   <li>On COMPLETE: emits {@code VM_CUSTOMIZATION_COMPLETE} entity event, detaches seed, deletes
 *       ISO file.
 *   <li>On timeout: emits {@code VM_CUSTOMIZATION_FAILED} entity event.
 * </ol>
 */
public class GuestCustomizationMonitor {

  private static final Logger log = LoggerFactory.getLogger(GuestCustomizationMonitor.class);

  private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(10);
  private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(20);

  /** An operating system install takes far longer than a first boot. */
  static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(60);

  /** How long an installed system whose agent answers is given to get an address. */
  private static final Duration INSTALL_ADDRESS_WAIT = Duration.ofMinutes(2);

  private final VmProvider provider;
  private final EntityEventQueue entityEventQueue;
  private final ObjectMapper objectMapper;
  private final ScheduledExecutorService scheduler;
  private final ExclusiveWork work;

  private final UUID vmId;
  private final String externalVmId;
  private final String seedIsoPath;
  private final String expectedHostname;
  private final boolean isWindows;

  private final Duration pollInterval;
  private Instant deadline;

  /** An unattended install from ISO: any agent answer means the installed system has booted. */
  private boolean installing;

  private Duration addressWait;
  private Instant addressDeadline;
  private GuestAgentInfo installedInfo;

  private ScheduledFuture<?> task;
  private ExclusiveWork.Claim claim;

  public GuestCustomizationMonitor(
      UUID vmId,
      String externalVmId,
      String seedIsoPath,
      String expectedHostname,
      boolean isWindows,
      VmProvider provider,
      EntityEventQueue entityEventQueue,
      ObjectMapper objectMapper,
      ScheduledExecutorService scheduler,
      ExclusiveWork work) {
    this(
        vmId,
        externalVmId,
        seedIsoPath,
        expectedHostname,
        isWindows,
        provider,
        entityEventQueue,
        objectMapper,
        scheduler,
        work,
        DEFAULT_POLL_INTERVAL,
        DEFAULT_TIMEOUT);
  }

  public GuestCustomizationMonitor(
      UUID vmId,
      String externalVmId,
      String seedIsoPath,
      String expectedHostname,
      boolean isWindows,
      VmProvider provider,
      EntityEventQueue entityEventQueue,
      ObjectMapper objectMapper,
      ScheduledExecutorService scheduler,
      ExclusiveWork work,
      Duration pollInterval,
      Duration timeout) {
    this.vmId = vmId;
    this.externalVmId = externalVmId;
    this.seedIsoPath = seedIsoPath;
    this.expectedHostname = expectedHostname;
    this.isWindows = isWindows;
    this.provider = provider;
    this.entityEventQueue = entityEventQueue;
    this.objectMapper = objectMapper;
    this.scheduler = scheduler;
    this.work = work;
    this.pollInterval = pollInterval;
    this.deadline = Instant.now().plus(timeout);
  }

  /**
   * Watches an unattended install instead of a first boot.
   *
   * @param remaining how much longer to wait for the installed system
   */
  public GuestCustomizationMonitor installing(Duration remaining) {
    return installing(remaining, INSTALL_ADDRESS_WAIT);
  }

  GuestCustomizationMonitor installing(Duration remaining, Duration addressWait) {
    this.installing = true;
    this.addressWait = addressWait;
    this.deadline = Instant.now().plus(remaining);
    return this;
  }

  /** Whether the claim on watching this VM was free. */
  public boolean start() {
    Optional<ExclusiveWork.Claim> free = work.tryClaim("customization:" + vmId);
    if (free.isEmpty()) {
      return false;
    }
    claim = free.get();
    log.info(
        "GuestCustomizationMonitor started: vmId={}, externalVmId={}, isWindows={}, deadline={}",
        vmId,
        externalVmId,
        isWindows,
        deadline);
    publishPhaseUpdate(
        CustomizationPhase.WAITING_AGENT,
        null,
        installing ? "Installing from ISO" : "Waiting for QEMU guest agent");
    task =
        scheduler.scheduleWithFixedDelay(
            this::poll, pollInterval.toSeconds(), pollInterval.toSeconds(), TimeUnit.SECONDS);
    return true;
  }

  private void poll() {
    if (!claim.held()) {
      log.warn("Another worker may watch VM {} by now", vmId);
      task.cancel(false);
      claim.close();
      return;
    }
    try {
      if (Instant.now().isAfter(deadline)) {
        if (installedInfo != null) {
          complete(true, "Installed", installedInfo);
          return;
        }
        if (installing) {
          finish(
              CustomizationPhase.UNCONFIRMED,
              "Install not confirmed: the guest agent did not answer. Check the VM console.",
              null);
          return;
        }
        log.warn("GuestCustomizationMonitor timeout: vmId={}", vmId);
        complete(
            false, "Customization timed out after " + DEFAULT_TIMEOUT.toMinutes() + " minutes");
        return;
      }

      GuestAgentInfo info = provider.queryGuestAgent(externalVmId).get(30, TimeUnit.SECONDS);

      if (installing) {
        confirmInstall(info);
        return;
      }

      if (!info.agentReachable()) {
        log.debug("QGA not yet reachable for vmId={}", vmId);
        return;
      }

      publishPhaseUpdate(CustomizationPhase.IN_PROGRESS, null, "QEMU guest agent online");

      if (isWindows) {
        pollWindows(info);
      } else {
        pollLinux(info);
      }
    } catch (TimeoutException e) {
      log.debug("QGA query timed out for vmId={} — will retry", vmId);
    } catch (Exception e) {
      log.warn("GuestCustomizationMonitor poll error for vmId={}: {}", vmId, e.getMessage(), e);
    }
  }

  /**
   * The agent can answer before the installed system has an address, so completion waits a short
   * while for one. The addresses are only read once, at completion.
   */
  private void confirmInstall(GuestAgentInfo info) {
    if (info.agentReachable()) {
      if (installedInfo == null) {
        addressDeadline = Instant.now().plus(addressWait);
      }
      installedInfo = info;
    }
    if (installedInfo != null
        && (hasUsableAddress(installedInfo) || !Instant.now().isBefore(addressDeadline))) {
      complete(true, "Installed", installedInfo);
    }
  }

  private static boolean hasUsableAddress(GuestAgentInfo info) {
    return info.ipAddresses() != null
        && info.ipAddresses().stream()
            .map(ip -> ip.toLowerCase(Locale.ROOT))
            .anyMatch(ip -> !ip.startsWith("fe80:") && !ip.startsWith("169.254."));
  }

  private void pollLinux(GuestAgentInfo info) {
    String ciStatus = info.cloudInitStatusJson();
    if (ciStatus == null || ciStatus.isBlank()) {
      publishPhaseUpdate(
          CustomizationPhase.IN_PROGRESS,
          "WAITING_CLOUD_INIT",
          "cloud-init status not yet available");
      return;
    }

    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> status = objectMapper.readValue(ciStatus, Map.class);
      Object v1 = status.get("v1");
      if (v1 instanceof Map<?, ?> v1map) {
        String stage = String.valueOf(v1map.get("stage"));
        String result = String.valueOf(v1map.get("result"));

        if ("done".equalsIgnoreCase(result) || "null".equals(stage)) {
          String errors = String.valueOf(v1map.get("errors"));
          if (!"[]".equals(errors) && !"null".equals(errors)) {
            complete(false, "cloud-init reported errors: " + errors);
            return;
          }
          complete(true, "cloud-init complete", info);
          return;
        }
        String subPhase = mapCloudInitStage(stage);
        publishPhaseUpdate(CustomizationPhase.IN_PROGRESS, subPhase, "cloud-init stage: " + stage);
      }
    } catch (Exception e) {
      log.debug("Could not parse cloud-init status for vmId={}: {}", vmId, e.getMessage());
    }
  }

  private void pollWindows(GuestAgentInfo info) {
    // Windows: use hostname match as completion signal (sysprep sets it during specialize).
    String reportedHostname = info.hostname();
    if (reportedHostname != null && !reportedHostname.isBlank()) {
      if (expectedHostname == null
          || reportedHostname.equalsIgnoreCase(expectedHostname)
          || reportedHostname.equalsIgnoreCase(
              expectedHostname.substring(0, Math.min(expectedHostname.length(), 15)))) {
        complete(true, "Windows customization complete — hostname confirmed", info);
      } else {
        publishPhaseUpdate(
            CustomizationPhase.IN_PROGRESS,
            null,
            "Windows hostname not yet set (got: " + reportedHostname + ")");
      }
    }
  }

  private void complete(boolean success, String message) {
    complete(success, message, null);
  }

  private void complete(boolean success, String message, GuestAgentInfo info) {
    finish(success ? CustomizationPhase.COMPLETE : CustomizationPhase.FAILED, message, info);
  }

  private void finish(CustomizationPhase phase, String message, GuestAgentInfo info) {
    task.cancel(false);
    // Kept for a moment, so that nobody starts again before the events below have been handled.
    scheduler.schedule(claim::close, 1, TimeUnit.MINUTES);
    boolean success = phase != CustomizationPhase.FAILED;
    // First, so that a worker that takes over from here still finds the VM and removes the seed.
    removeSeed();
    publishPhaseUpdate(phase, null, message);

    Map<String, Object> payload = new HashMap<>();
    payload.put("customizationPhase", phase.name());
    payload.put("customizationMessage", message);
    if (info != null) {
      if (info.ipAddresses() != null && !info.ipAddresses().isEmpty()) {
        payload.put("ip_addresses", info.ipAddresses());
      }
      if (info.hostname() != null) {
        payload.put("hostname", info.hostname());
      }
    }

    String eventType =
        success
            ? EntityEventTypes.VM_CUSTOMIZATION_COMPLETE
            : EntityEventTypes.VM_CUSTOMIZATION_FAILED;
    entityEventQueue.publishEntityEvent(EntityType.VM, vmId, eventType, null, payload);

    log.info(
        "GuestCustomizationMonitor complete: vmId={}, success={}, message={}",
        vmId,
        success,
        message);
  }

  private void removeSeed() {
    if (seedIsoPath != null && !seedIsoPath.isBlank()) {
      try {
        provider.detachCustomizationSeed(externalVmId, seedIsoPath).get(30, TimeUnit.SECONDS);
      } catch (Exception e) {
        log.warn("Failed to detach customization seed for vmId={}: {}", vmId, e.getMessage());
      }
      try {
        Files.deleteIfExists(Path.of(seedIsoPath));
        log.info("Deleted seed ISO: {}", seedIsoPath);
      } catch (IOException e) {
        log.warn("Failed to delete seed ISO {}: {}", seedIsoPath, e.getMessage());
      }
    }
  }

  private void publishPhaseUpdate(CustomizationPhase phase, String subPhase, String message) {
    try {
      CustomizationStatus status = new CustomizationStatus();
      status.setPhase(phase);
      status.setSubPhase(subPhase);
      status.setMessage(message);
      if (phase == CustomizationPhase.COMPLETE
          || phase == CustomizationPhase.FAILED
          || phase == CustomizationPhase.UNCONFIRMED) {
        status.setCompletedAt(Instant.now());
      }
      Map<String, Object> payload = new HashMap<>();
      payload.put("customizationStatus", objectMapper.writeValueAsString(status));
      entityEventQueue.publishEntityEvent(
          EntityType.VM, vmId, EntityEventTypes.VM_CUSTOMIZATION_STATUS_UPDATED, null, payload);
    } catch (Exception e) {
      log.warn(
          "Failed to publish customization phase update for vmId={}: {}", vmId, e.getMessage());
    }
  }

  private static String mapCloudInitStage(String stage) {
    if (stage == null) return null;
    return switch (stage.toLowerCase()) {
      case "network" -> "NETWORK_CONFIG";
      case "config" -> "CONFIG";
      case "final" -> "SCRIPTS_POST";
      default -> stage.toUpperCase();
    };
  }
}
