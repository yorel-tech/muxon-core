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
package com.yorel.muxon.providers.libvirt;

import static org.libvirt.DomainInfo.DomainState.VIR_DOMAIN_RUNNING;

import com.yorel.muxon.api.model.VmPowerState;
import com.yorel.muxon.api.model.VmStatus;
import com.yorel.muxon.db.model.NodeEntity;
import com.yorel.muxon.db.repository.NodeRepository;
import com.yorel.muxon.providers.AttachedDevice;
import com.yorel.muxon.providers.GuestAgentInfo;
import com.yorel.muxon.providers.IsoAttachment;
import com.yorel.muxon.providers.ProviderCapabilities;
import com.yorel.muxon.providers.ProviderError;
import com.yorel.muxon.providers.Reference;
import com.yorel.muxon.providers.ResourceLimits;
import com.yorel.muxon.providers.ValidationResult;
import com.yorel.muxon.providers.VmConsoleConnectionInfo;
import com.yorel.muxon.providers.VmConsoleRequest;
import com.yorel.muxon.providers.VmConsoleType;
import com.yorel.muxon.providers.VmCreationRequest;
import com.yorel.muxon.providers.VmCreationResult;
import com.yorel.muxon.providers.VmDeletionRequest;
import com.yorel.muxon.providers.VmDeletionResult;
import com.yorel.muxon.providers.VmDeviceRequest;
import com.yorel.muxon.providers.VmDiskChangeRequest;
import com.yorel.muxon.providers.VmDiskSize;
import com.yorel.muxon.providers.VmInfo;
import com.yorel.muxon.providers.VmIsoAttachProviderRequest;
import com.yorel.muxon.providers.VmIsoDetachProviderRequest;
import com.yorel.muxon.providers.VmListRequest;
import com.yorel.muxon.providers.VmMoveCheck;
import com.yorel.muxon.providers.VmMoveCheckRequest;
import com.yorel.muxon.providers.VmMoveRequest;
import com.yorel.muxon.providers.VmMoveResult;
import com.yorel.muxon.providers.VmNicChangeRequest;
import com.yorel.muxon.providers.VmOperationRequest;
import com.yorel.muxon.providers.VmOperationResult;
import com.yorel.muxon.providers.VmProvider;
import com.yorel.muxon.providers.VmResizeRequest;
import com.yorel.muxon.providers.VmResizeResult;
import com.yorel.muxon.providers.VmSnapshotRequest;
import com.yorel.muxon.providers.VmTemplateExportRequest;
import com.yorel.muxon.providers.VmTemplateExportResult;
import com.yorel.muxon.providers.VmTuning;
import com.yorel.muxon.providers.network.NetworkProvider;
import com.yorel.muxon.providers.network.NicAttachmentRef;
import com.yorel.muxon.providers.network.ResolvedNicAttachment;
import com.yorel.muxon.spi.queue.CommandCheckpoint;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.DomainInfo;
import org.libvirt.DomainInterface;
import org.libvirt.LibvirtException;
import org.libvirt.SchedParameter;
import org.libvirt.SchedUlongParameter;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Muxon Libvirt Provider implementation. Manages VM operations on multiple KVM/QEMU hypervisors via
 * libvirt API.
 *
 * <p>Unlike Proxmox which manages multiple nodes natively, Libvirt SDK manages only one node at a
 * time. This provider manages multiple Libvirt nodes and implements placement logic to distribute
 * VMs across nodes based on available resources.
 */
public class LibvirtVmProvider implements VmProvider {

  private static final Logger logger = LoggerFactory.getLogger(LibvirtVmProvider.class);

  private final UUID providerId;
  private final LibvirtMultiNodeConnectionManager multiNodeManager;
  private final Map<UUID, UUID> vmToNodeMapping = new HashMap<>();
  private static final Duration MOVE_POLL_INTERVAL = Duration.ofSeconds(2);
  private NetworkProvider networkProvider;

  /**
   * Creates a new Libvirt VM provider instance.
   *
   * @param providerId The provider ID
   * @param nodeRepository The node repository for database access
   */
  public LibvirtVmProvider(UUID providerId, NodeRepository nodeRepository) {
    this.providerId = providerId;
    this.multiNodeManager = new LibvirtMultiNodeConnectionManager(providerId, nodeRepository);
  }

  public void setNetworkProvider(NetworkProvider networkProvider) {
    this.networkProvider = networkProvider;
  }

  @Override
  public String id() {
    return "libvirt-" + providerId;
  }

  @Override
  public String description() {
    List<NodeEntity> nodes = multiNodeManager.getAllNodes();
    return "Muxon Libvirt provider managing " + nodes.size() + " node(s)";
  }

  @Override
  public CompletableFuture<VmCreationResult> createVm(VmCreationRequest request) {
    logger.info("Creating VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          Connect connection = null;
          try {
            // The worker has chosen it, by the same rules as on every other hypervisor.
            UUID nodeId =
                request
                    .providerContext()
                    .getTargetResource()
                    .map(Reference::internalId)
                    .orElseThrow(() -> new IllegalStateException("The VM has no node to go on"));

            connection = multiNodeManager.getConnection(nodeId);

            List<String> hostDevices = LibvirtDeviceXml.hostDevices(connection, request.devices());
            List<String> diskPaths = createDisks(connection, request);
            if (diskPaths == null) {
              return VmCreationResult.failure(
                  ProviderError.builder()
                      .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                      .message("Failed to create disk image in storage pool")
                      .providerErrorCode("LIBVIRT_STORAGE_ERROR")
                      .retryable(false)
                      .build());
            }

            List<IsoAttachment> resolvedIsos = new ArrayList<>();
            StoragePool pathPool = null;
            try {
              pathPool = connection.storagePoolLookupByName("default");
              if (pathPool.isActive() == 0) {
                pathPool.create(0);
              }
              String poolPath = poolTargetPath(pathPool);
              if (request.installIso() != null) {
                // First in the list, so it is the CD-ROM the VM boots when its disk is empty.
                resolvedIsos.add(
                    new IsoAttachment(
                        resolveStoragePath(poolPath, request.installIso().isoPath()),
                        LibvirtXmlBuilder.INSTALL_ISO_DEVICE,
                        false,
                        request.installIso().metadata()));
              }
              for (IsoAttachment iso : request.isoAttachments()) {
                String abs = resolveStoragePath(poolPath, iso.isoPath());
                resolvedIsos.add(
                    new IsoAttachment(abs, iso.deviceName(), iso.bootable(), iso.metadata()));
              }
            } finally {
              if (pathPool != null) {
                try {
                  pathPool.free();
                } catch (LibvirtException e) {
                  logger.warn("Error freeing pool: {}", e.getMessage());
                }
              }
            }

            // Resolve NIC attachment from subnet context (task 10.2)
            ResolvedNicAttachment resolvedNic = null;
            if (request.nicAttachments().isEmpty()
                && networkProvider != null
                && request.subnetId() != null) {
              try {
                NicAttachmentRef nicRef =
                    new NicAttachmentRef(
                        request.subnetId(),
                        request.subnetCidr(),
                        request.subnetProviderHandle(),
                        request.fabricNetworkExternalId(),
                        request.fabricNetworkType(),
                        request.securityGroupIds());
                resolvedNic = networkProvider.resolveNicAttachment(nicRef).join();
              } catch (Exception e) {
                logger.warn(
                    "Failed to resolve NIC attachment for subnet {}, falling back to default: {}",
                    request.subnetId(),
                    e.getMessage());
              }
            }

            String domainXml =
                LibvirtXmlBuilder.buildDomainXml(
                    request.vmId(),
                    request.spec(),
                    diskPaths,
                    resolvedIsos,
                    request.customizationSeed(),
                    request.enableGuestAgent(),
                    !request.nicAttachments().isEmpty()
                        ? request.nicAttachments()
                        : resolvedNic == null ? List.of() : List.of(resolvedNic),
                    request.cpuModel(),
                    hostDevices);

            logger.debug("Libvirt domain XML for VM {}: {}", request.vmId(), domainXml);

            Domain domain = connection.domainDefineXML(domainXml);
            domain.create();

            synchronized (vmToNodeMapping) {
              vmToNodeMapping.put(request.vmId(), nodeId);
            }

            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully created VM {} on node {} with external ID: {}",
                request.vmId(),
                nodeId,
                domain.getName());

            return VmCreationResult.success(domain.getName(), vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to create VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmCreationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to create VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .details(
                        Map.of(
                            "libvirtError", e.getError().toString(),
                            "libvirtMessage", e.getMessage()))
                    .build());
          }
        });
  }

  /**
   * Creates all disks of a new VM and returns their paths in disk order. Returns null, and removes
   * the disks already created, if one of them fails.
   */
  private List<String> createDisks(Connect connection, VmCreationRequest request) {
    List<Long> sizes = VmDiskSize.diskSizesMb(request.spec(), 0);
    List<String> paths = new ArrayList<>();
    for (int i = 0; i < sizes.size(); i++) {
      String volName = diskVolumeName(request.vmId(), i);
      String image = request.diskImagePath(i);
      String poolName = diskPoolName(request, i);
      String path =
          image == null
              ? createDiskVolume(connection, request.vmId(), poolName, volName, sizes.get(i))
              : createDiskFromTemplate(
                  connection, request.vmId(), poolName, volName, image, sizes.get(i));
      if (path == null) {
        for (int created = 0; created < i; created++) {
          deleteDiskVolume(
              connection, diskPoolName(request, created), diskVolumeName(request.vmId(), created));
        }
        return null;
      }
      paths.add(path);
    }
    return paths;
  }

  private static String diskVolumeName(UUID vmId, int disk) {
    return "vm-" + vmId + (disk == 0 ? "" : "-disk-" + disk) + ".qcow2";
  }

  private static String diskPoolName(VmCreationRequest request, int disk) {
    String chosen = request.diskStorageName(disk);
    return chosen != null ? chosen : "default";
  }

  /** Disks are qcow2 files, which only a pool backed by a directory or file system can hold. */
  static boolean holdsFiles(String poolXml) {
    return poolXml.matches("(?s).*<pool\\s+type=['\"](dir|fs|netfs|gluster)['\"].*");
  }

  private StoragePool filePool(Connect connection, String poolName) throws LibvirtException {
    StoragePool pool = connection.storagePoolLookupByName(poolName);
    if (pool.isActive() == 0) {
      pool.create(0);
    }
    if (!"default".equals(poolName) && !holdsFiles(pool.getXMLDesc(0))) {
      pool.free();
      throw new IllegalArgumentException(
          "Storage pool " + poolName + " cannot hold VM disks; use a directory or NFS pool");
    }
    return pool;
  }

  private void deleteDiskVolume(Connect connection, String poolName, String volName) {
    StoragePool pool = null;
    try {
      pool = connection.storagePoolLookupByName(poolName);
      pool.storageVolLookupByName(volName).delete(0);
    } catch (LibvirtException e) {
      logger.warn("Failed to delete disk volume {}: {}", volName, e.getMessage());
    } finally {
      if (pool != null) {
        try {
          pool.free();
        } catch (LibvirtException e) {
          logger.warn("Error freeing pool: {}", e.getMessage());
        }
      }
    }
  }

  private static long capacityMib(long sizeMb) {
    return sizeMb > 0 ? sizeMb : LibvirtXmlBuilder.DEFAULT_DISK_CAPACITY_MIB;
  }

  /**
   * Creates a qcow2 disk volume in the named libvirt storage pool and returns its path. The pool
   * must exist (e.g. "default" dir pool at /var/lib/libvirt/images).
   *
   * @param connection Active libvirt connection
   * @param vmId VM UUID
   * @param volName Name of the volume to create
   * @param sizeMb Disk size, or 0 for the default size
   * @return Absolute path to the created volume, or null on failure
   */
  private String createDiskVolume(
      Connect connection, UUID vmId, String poolName, String volName, long sizeMb) {
    StoragePool pool = null;
    StorageVol vol = null;
    try {
      pool = filePool(connection, poolName);
      String volXml = LibvirtXmlBuilder.buildVolumeXml(volName, capacityMib(sizeMb));
      vol = pool.storageVolCreateXML(volXml, 0);
      String path = vol.getPath();
      logger.debug("Created disk volume {} for VM {} at {}", volName, vmId, path);
      return path;
    } catch (LibvirtException e) {
      logger.error("Failed to create disk volume for VM {}: {}", vmId, e.getMessage(), e);
      return null;
    } finally {
      if (vol != null) {
        try {
          vol.free();
        } catch (LibvirtException e) {
          logger.warn("Error freeing volume: {}", e.getMessage());
        }
      }
      if (pool != null) {
        try {
          pool.free();
        } catch (LibvirtException e) {
          logger.warn("Error freeing pool: {}", e.getMessage());
        }
      }
    }
  }

  private static final int VIR_DOMAIN_AFFECT_LIVE = 1;
  private static final int VIR_DOMAIN_AFFECT_CONFIG = 2;
  private static final int VIR_DOMAIN_XML_INACTIVE = 2;

  private static final String KEPT_DEVICES = "keptDevices";

  private String createDiskFromTemplate(
      Connect connection,
      UUID vmId,
      String poolName,
      String volName,
      String templatePath,
      long sizeMb) {
    StoragePool pool = null;
    try {
      // Template images are in the default pool, wherever the new disk goes.
      StoragePool images = connection.storagePoolLookupByName("default");
      if (images.isActive() == 0) {
        images.create(0);
      }
      String poolPath = poolTargetPath(images);
      images.free();
      pool = filePool(connection, poolName);
      String backing = resolveStoragePath(poolPath, templatePath);
      String volXml = LibvirtXmlBuilder.buildVolumeXml(volName, capacityMib(sizeMb));
      StorageVol vol = pool.storageVolCreateXML(volXml, 0);
      String destPath = vol.getPath();
      vol.free();
      vol = null;
      if (!runQemuImgCreateBacking(backing, destPath, sizeMb)) {
        try {
          pool.storageVolLookupByName(volName).delete(0);
        } catch (LibvirtException ignored) {
        }
        return null;
      }
      return destPath;
    } catch (LibvirtException e) {
      logger.error("Failed to create disk from template for VM {}: {}", vmId, e.getMessage(), e);
      return null;
    } finally {
      if (pool != null) {
        try {
          pool.free();
        } catch (LibvirtException e) {
          logger.warn("Error freeing pool: {}", e.getMessage());
        }
      }
    }
  }

  private String poolTargetPath(StoragePool pool) throws LibvirtException {
    String xml = pool.getXMLDesc(0);
    int start = xml.indexOf("<path>");
    if (start < 0) {
      return "/var/lib/libvirt/images";
    }
    int end = xml.indexOf("</path>", start);
    if (end < 0) {
      return "/var/lib/libvirt/images";
    }
    return xml.substring(start + 6, end).trim();
  }

  private String resolveStoragePath(String poolPath, String relativeOrAbsolute) {
    if (relativeOrAbsolute == null || relativeOrAbsolute.isBlank()) {
      return "";
    }
    String p = relativeOrAbsolute.trim();
    if (p.startsWith("/")) {
      return p;
    }
    String base = poolPath.endsWith("/") ? poolPath.substring(0, poolPath.length() - 1) : poolPath;
    return base + "/" + p;
  }

  /**
   * Creates a disk on top of a template image. It is as large as the image, or as {@code sizeMb} if
   * that is larger; a smaller disk would cut off the image.
   */
  static boolean runQemuImgCreateBacking(String backingFile, String newQcow2Path, long sizeMb) {
    if (!runQemuImg("create", "-f", "qcow2", "-F", "qcow2", "-b", backingFile, newQcow2Path)) {
      return false;
    }
    if (sizeMb <= 0) {
      return true;
    }
    try {
      if (virtualSizeBytes(newQcow2Path) >= sizeMb * 1024 * 1024) {
        return true;
      }
    } catch (IOException e) {
      logger.error("Cannot read the size of {}: {}", newQcow2Path, e.getMessage(), e);
      return false;
    }
    return runQemuImg("resize", "-f", "qcow2", newQcow2Path, sizeMb + "M");
  }

  /** Virtual size from a qcow2 header: a big-endian 64-bit integer at offset 24. */
  private static long virtualSizeBytes(String qcow2Path) throws IOException {
    try (DataInputStream in = new DataInputStream(Files.newInputStream(Path.of(qcow2Path)))) {
      in.skipNBytes(24);
      return in.readLong();
    }
  }

  private static boolean runQemuImg(String... args) {
    List<String> command = new ArrayList<>(List.of("qemu-img"));
    command.addAll(List.of(args));
    try {
      Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
      String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      int code = p.waitFor();
      if (code != 0) {
        logger.error("qemu-img {} failed ({}): {}", args[0], code, output);
        return false;
      }
      return true;
    } catch (Exception e) {
      logger.error("qemu-img {} error: {}", args[0], e.getMessage(), e);
      return false;
    }
  }

  private boolean runQemuImgConvert(String src, String dest) {
    try {
      Path destPath = Path.of(dest);
      if (destPath.getParent() != null) {
        Files.createDirectories(destPath.getParent());
      }
      ProcessBuilder pb = new ProcessBuilder("qemu-img", "convert", "-O", "qcow2", src, dest);
      pb.redirectErrorStream(true);
      Process p = pb.start();
      p.getInputStream().readAllBytes();
      int code = p.waitFor();
      return code == 0;
    } catch (Exception e) {
      logger.error("qemu-img convert error: {}", e.getMessage(), e);
      return false;
    }
  }

  private static String extractFirstDiskSourceFile(String domainXml) {
    int diskPos = 0;
    while (diskPos < domainXml.length()) {
      int d = domainXml.indexOf("device='disk'", diskPos);
      if (d < 0) {
        d = domainXml.indexOf("device=\"disk\"", diskPos);
      }
      if (d < 0) {
        return null;
      }
      int endDisk = domainXml.indexOf("</disk>", d);
      if (endDisk < 0) {
        return null;
      }
      String chunk = domainXml.substring(d, endDisk);
      int f = chunk.indexOf("file='");
      if (f >= 0) {
        int q = chunk.indexOf('\'', f + 6);
        if (q > f) {
          return chunk.substring(f + 6, q);
        }
      }
      f = chunk.indexOf("file=\"");
      if (f >= 0) {
        int q = chunk.indexOf('"', f + 6);
        if (q > f) {
          return chunk.substring(f + 6, q);
        }
      }
      diskPos = endDisk + 1;
    }
    return null;
  }

  @Override
  public CompletableFuture<VmDeletionResult> deleteVm(VmDeletionRequest request) {
    logger.info("Deleting VM {} from Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              logger.warn("VM {} not found on any node", request.vmId());
              return VmDeletionResult.failure("VM not found");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmDeletionResult.failure("VM not found");
            }

            String domainName = domain.getName();

            if (domain.isActive() == 1) {
              logger.debug("Stopping VM {} before deletion", domainName);
              domain.destroy();
            }

            // Libvirt refuses to undefine a domain that still has snapshots.
            for (String snapshot : domain.snapshotListNames()) {
              domain.snapshotLookupByName(snapshot).delete(0);
            }

            domain.undefine();

            synchronized (vmToNodeMapping) {
              vmToNodeMapping.remove(request.vmId());
            }

            logger.info(
                "Successfully deleted VM {} from Libvirt provider {}", request.vmId(), providerId);

            return VmDeletionResult.success();

          } catch (LibvirtException e) {
            logger.error(
                "Failed to delete VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmDeletionResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to delete VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> startVm(VmOperationRequest request) {
    logger.info("Starting VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmOperationResult.failure("VM not found");
            }

            if (domain.isActive() == 1) {
              logger.debug("VM {} is already running", request.vmId());
              return VmOperationResult.failure("VM is already running");
            }

            domain.create();
            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully started VM {} on Libvirt provider {}", request.vmId(), providerId);

            return VmOperationResult.success(vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to start VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to start VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> stopVm(VmOperationRequest request) {
    logger.info("Stopping VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmOperationResult.failure("VM not found");
            }

            if (domain.isActive() == 0) {
              logger.debug("VM {} is already stopped", request.vmId());
              return VmOperationResult.failure("VM is already stopped");
            }

            domain.destroy();
            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully stopped VM {} on Libvirt provider {}", request.vmId(), providerId);

            return VmOperationResult.success(vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to stop VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to stop VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> restartVm(VmOperationRequest request) {
    logger.info("Restarting VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmOperationResult.failure("VM not found");
            }

            domain.reboot(0);
            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully restarted VM {} on Libvirt provider {}", request.vmId(), providerId);

            return VmOperationResult.success(vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to restart VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to restart VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> suspendVm(VmOperationRequest request) {
    logger.info("Suspending VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmOperationResult.failure("VM not found");
            }

            if (domain.isActive() == 0) {
              logger.debug("VM {} is not running", request.vmId());
              return VmOperationResult.failure("VM is not running");
            }

            domain.managedSave();
            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully suspended VM {} on Libvirt provider {}", request.vmId(), providerId);

            return VmOperationResult.success(vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to suspend VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to suspend VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> resumeVm(VmOperationRequest request) {
    logger.info("Resuming VM {} on Libvirt provider {}", request.vmId(), providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }

            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());

            if (domain == null) {
              logger.warn("VM {} not found on Libvirt provider {}", request.vmId(), providerId);
              return VmOperationResult.failure("VM not found");
            }

            domain.managedSaveRemove();
            domain.create();
            VmInfo vmInfo = getVmInfoFromDomain(domain);

            logger.info(
                "Successfully resumed VM {} on Libvirt provider {}", request.vmId(), providerId);

            return VmOperationResult.success(vmInfo);

          } catch (LibvirtException e) {
            logger.error(
                "Failed to resume VM {} on Libvirt provider {}: {}",
                request.vmId(),
                providerId,
                e.getMessage(),
                e);

            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message("Failed to resume VM: " + e.getMessage())
                    .providerErrorCode("LIBVIRT_ERROR")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<Optional<VmInfo>> getVmInfo(String externalVmId) {
    logger.debug("Getting VM info for {} on Libvirt provider {}", externalVmId, providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<NodeEntity> nodes = multiNodeManager.getAllNodes();
          for (NodeEntity node : nodes) {
            try {
              Connect connection = multiNodeManager.getConnection(node.getId());
              Domain domain = connection.domainLookupByName(externalVmId);

              if (domain != null) {
                return Optional.of(getVmInfoFromDomain(domain));
              }
            } catch (LibvirtException e) {
              logger.debug("VM {} not found on node {}", externalVmId, node.getName());
            }
          }

          logger.debug("VM {} not found on any node", externalVmId);
          return Optional.empty();
        });
  }

  @Override
  public CompletableFuture<List<VmInfo>> listVms(VmListRequest request) {
    logger.debug("Listing VMs on Libvirt provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<VmInfo> vmList = new ArrayList<>();
          List<NodeEntity> nodes = multiNodeManager.getAllNodes();

          for (NodeEntity node : nodes) {
            try {
              Connect connection = multiNodeManager.getConnection(node.getId());
              int[] activeDomainIds = connection.listDomains();
              String[] inactiveDomainIds = connection.listDefinedDomains();

              for (int domainId : activeDomainIds) {
                try {
                  Domain domain = connection.domainLookupByID(domainId);
                  vmList.add(getVmInfoFromDomain(domain));
                } catch (LibvirtException e) {
                  logger.warn(
                      "Failed to get info for active domain {} on node {}: {}",
                      domainId,
                      node.getName(),
                      e.getMessage());
                }
              }

              for (String domainName : inactiveDomainIds) {
                try {
                  Domain domain = connection.domainLookupByName(domainName);
                  vmList.add(getVmInfoFromDomain(domain));
                } catch (LibvirtException e) {
                  logger.warn(
                      "Failed to get info for inactive domain {} on node {}: {}",
                      domainName,
                      node.getName(),
                      e.getMessage());
                }
              }
            } catch (LibvirtException e) {
              logger.error("Failed to list VMs on node {}: {}", node.getName(), e.getMessage(), e);
            }
          }

          logger.info("Found {} VMs across {} nodes", vmList.size(), nodes.size());
          return vmList;
        });
  }

  @Override
  public CompletableFuture<ProviderCapabilities> getCapabilities() {
    logger.debug("Getting capabilities for Libvirt provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<NodeEntity> nodes = multiNodeManager.getActiveNodes();
          if (nodes.isEmpty()) {
            logger.warn("No active nodes available for capability detection");
            return ProviderCapabilities.builder()
                .supportedCpuTypes(List.of())
                .supportedStorageClasses(List.of())
                .supportedNetworkTypes(List.of())
                .supportedOsTypes(List.of())
                .resourceLimits(ResourceLimits.builder().build())
                .features(Map.of())
                .build();
          }

          try {
            Connect connection = multiNodeManager.getConnection(nodes.get(0).getId());
            String capabilitiesXml = connection.getCapabilities();
            LibvirtCapabilities caps = LibvirtCapabilitiesParser.parse(capabilitiesXml);

            logger.debug("Libvirt provider {} capabilities: {}", providerId, caps);

            return ProviderCapabilities.builder()
                .supportedCpuTypes(caps.getSupportedCpuTypes())
                .supportedStorageClasses(caps.getSupportedDiskTypes())
                .supportedNetworkTypes(caps.getSupportedNetworkModels())
                .supportedOsTypes(List.of("linux", "windows", "bsd"))
                .resourceLimits(
                    ResourceLimits.builder()
                        .maxCpuCores(caps.getMaxCpuCores())
                        .maxMemoryMb(caps.getMaxMemoryMb())
                        .maxStorageGb(caps.getMaxStorageGb())
                        .maxVms(caps.getMaxVms())
                        .build())
                .features(
                    Map.of(
                        "virtio", caps.supportsVirtio(),
                        "nestedVirtualization", caps.supportsNestedVirtualization(),
                        "liveMigration", caps.supportsLiveMigration(),
                        "multiNode", true))
                .build();

          } catch (LibvirtException e) {
            logger.error(
                "Failed to get capabilities for Libvirt provider {}: {}",
                providerId,
                e.getMessage(),
                e);

            return ProviderCapabilities.builder()
                .supportedCpuTypes(List.of())
                .supportedStorageClasses(List.of())
                .supportedNetworkTypes(List.of())
                .supportedOsTypes(List.of())
                .resourceLimits(ResourceLimits.builder().build())
                .features(Map.of())
                .build();
          }
        });
  }

  /** VIR_DOMAIN_XML_INACTIVE */
  /** The weight of a VM that has none, with version 2 of the kernel's control groups. */
  private static final int DEFAULT_CPU_WEIGHT = 100;

  private static final int XML_INACTIVE = 2;

  @Override
  public CompletableFuture<VmResizeResult> resizeVm(VmResizeRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          Integer cpus = null;
          Integer memoryMb = null;
          Map<Integer, Long> disks = new java.util.TreeMap<>();
          try {
            Connect connection = connectionFor(request.vmId());
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());
            boolean running = domain.isActive() == 1;
            if (request.cpus() != null || request.memoryMb() != null) {
              if (running) {
                return VmResizeResult.failure("Stop the VM before you change its CPUs or memory");
              }
              connection.domainDefineXML(
                  LibvirtDomainEdits.withSize(
                      domain.getXMLDesc(XML_INACTIVE), request.cpus(), request.memoryMb()));
              cpus = request.cpus();
              memoryMb = request.memoryMb();
            }
            String xml = domain.getXMLDesc(0);
            for (Map.Entry<Integer, Long> disk : request.diskSizesMb().entrySet()) {
              String device = LibvirtXmlBuilder.diskDevice(disk.getKey());
              String file = LibvirtDomainEdits.diskFile(xml, device);
              long bytes = disk.getValue() * 1024L * 1024L;
              if (running) {
                domain.blockResize(device, bytes / 1024L, 0);
              } else {
                connection.storageVolLookupByPath(file).resize(bytes, 0);
              }
              disks.put(disk.getKey(), disk.getValue());
            }
            return new VmResizeResult(cpus, memoryMb, disks, null);
          } catch (LibvirtException | RuntimeException e) {
            logger.error("Failed to resize VM {}: {}", request.vmId(), e.getMessage(), e);
            return new VmResizeResult(
                cpus, memoryMb, disks, "Failed to resize VM: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> tuneVm(
      UUID vmId, String externalVmId, VmTuning tuning) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Connect connection = connectionFor(vmId);
            Domain domain = connection.domainLookupByUUIDString(vmId.toString());
            connection.domainDefineXML(
                LibvirtDomainEdits.withCpuWeight(
                    domain.getXMLDesc(XML_INACTIVE), tuning.cpuWeight()));
            if (domain.isActive() == 1) {
              // The definition counts from the next start only.
              SchedUlongParameter weight =
                  new SchedUlongParameter(
                      tuning.cpuWeight() == null ? DEFAULT_CPU_WEIGHT : tuning.cpuWeight());
              weight.field = "cpu_shares";
              domain.setSchedulerParameters(new SchedParameter[] {weight});
            }
            return VmOperationResult.success(null);
          } catch (LibvirtException | RuntimeException e) {
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> markVm(UUID vmId, String externalVmId) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            LibvirtMark.put(connectionFor(vmId).domainLookupByUUIDString(vmId.toString()));
            return VmOperationResult.success(null);
          } catch (LibvirtException | RuntimeException e) {
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> createSnapshot(VmSnapshotRequest request) {
    return snapshotOperation(
        "snapshot",
        request,
        domain -> {
          if (hasSnapshot(domain, request.snapshotName())) {
            return null;
          }
          // An internal snapshot of a running domain always holds its memory.
          if (domain.isActive() == 1 && !request.includeMemory()) {
            throw new IllegalStateException(
                "On this hypervisor, a snapshot of a running VM must include its memory");
          }
          domain.snapshotCreateXML(
              LibvirtDomainEdits.snapshotXml(request.snapshotName(), request.description()));
          return null;
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> deleteSnapshot(VmSnapshotRequest request) {
    return snapshotOperation(
        "delete the snapshot of",
        request,
        domain -> {
          if (hasSnapshot(domain, request.snapshotName())) {
            domain.snapshotLookupByName(request.snapshotName()).delete(0);
          }
          return null;
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> revertSnapshot(VmSnapshotRequest request) {
    return snapshotOperation(
        "revert",
        request,
        domain -> {
          List<String> devices = keptDevices(domain);
          domain.revertToSnapshot(domain.snapshotLookupByName(request.snapshotName()));
          giveBack(domain, devices);
          return getVmInfoFromDomain(domain);
        });
  }

  @FunctionalInterface
  private interface DomainAction {
    VmInfo apply(Domain domain) throws LibvirtException;
  }

  /**
   * The devices that the VM has before it is reverted. The snapshot has those of its day, which
   * another VM may have by now.
   */
  @SuppressWarnings("unchecked")
  private static List<String> keptDevices(Domain domain) throws LibvirtException {
    CommandCheckpoint checkpoint = CommandCheckpoint.current();
    if (checkpoint.state().get(KEPT_DEVICES) instanceof List<?> kept) {
      return (List<String>) kept;
    }
    List<String> devices =
        LibvirtDeviceXml.hostDevicesIn(domain.getXMLDesc(VIR_DOMAIN_XML_INACTIVE));
    checkpoint.put(Map.of(KEPT_DEVICES, devices));
    return devices;
  }

  private static void giveBack(Domain domain, List<String> devices) throws LibvirtException {
    List<String> now = LibvirtDeviceXml.hostDevicesIn(domain.getXMLDesc(VIR_DOMAIN_XML_INACTIVE));
    for (String device : without(now, devices)) {
      domain.detachDeviceFlags(device, deviceFlags(domain));
    }
    for (String device : without(devices, now)) {
      domain.attachDeviceFlags(device, deviceFlags(domain));
    }
  }

  private static List<String> without(List<String> devices, List<String> others) {
    List<String> sources = others.stream().map(LibvirtDeviceXml::hostDeviceSource).toList();
    return devices.stream()
        .filter(device -> !sources.contains(LibvirtDeviceXml.hostDeviceSource(device)))
        .toList();
  }

  private CompletableFuture<VmOperationResult> snapshotOperation(
      String operation, VmSnapshotRequest request, DomainAction action) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Domain domain =
                connectionFor(request.vmId()).domainLookupByUUIDString(request.vmId().toString());
            return VmOperationResult.success(action.apply(domain));
          } catch (LibvirtException | RuntimeException e) {
            logger.error("Failed to {} VM {}: {}", operation, request.vmId(), e.getMessage(), e);
            return VmOperationResult.failure("Failed to " + operation + " VM: " + e.getMessage());
          }
        });
  }

  private static boolean hasSnapshot(Domain domain, String name) throws LibvirtException {
    return List.of(domain.snapshotListNames()).contains(name);
  }

  private Connect connectionFor(UUID vmId) throws LibvirtException {
    UUID nodeId = findNodeForVm(vmId);
    if (nodeId == null) {
      throw new IllegalStateException("VM not found on any node");
    }
    return multiNodeManager.getConnection(nodeId);
  }

  @Override
  public CompletableFuture<VmOperationResult> attachIso(VmIsoAttachProviderRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }
            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());
            StoragePool pool = connection.storagePoolLookupByName("default");
            if (pool.isActive() == 0) {
              pool.create(0);
            }
            try {
              String poolPath = poolTargetPath(pool);
              String isoAbs = resolveStoragePath(poolPath, request.isoPath());
              String dev = request.deviceName();
              domain.attachDeviceFlags(
                  LibvirtXmlBuilder.cdromAttachXml(isoAbs, dev),
                  VIR_DOMAIN_AFFECT_LIVE | VIR_DOMAIN_AFFECT_CONFIG);
              return VmOperationResult.success(getVmInfoFromDomain(domain));
            } finally {
              pool.free();
            }
          } catch (LibvirtException e) {
            logger.error("attachIso failed: {}", e.getMessage(), e);
            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message(e.getMessage())
                    .providerErrorCode("LIBVIRT_ATTACH_ISO")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> detachIso(VmIsoDetachProviderRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(request.vmId());
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }
            Connect connection = multiNodeManager.getConnection(nodeId);
            Domain domain = connection.domainLookupByUUIDString(request.vmId().toString());
            String xml =
                "<disk type='file' device='cdrom'>"
                    + "<target dev='"
                    + ("install".equals(request.deviceName())
                        ? LibvirtXmlBuilder.INSTALL_ISO_DEVICE
                        : request.deviceName())
                    + "' bus='sata'/>"
                    + "</disk>";
            domain.detachDeviceFlags(xml, VIR_DOMAIN_AFFECT_LIVE | VIR_DOMAIN_AFFECT_CONFIG);
            return VmOperationResult.success(getVmInfoFromDomain(domain));
          } catch (LibvirtException e) {
            logger.error("detachIso failed: {}", e.getMessage(), e);
            return VmOperationResult.failure(
                ProviderError.builder()
                    .code(LibvirtErrorHandler.mapLibvirtError(e))
                    .message(e.getMessage())
                    .providerErrorCode("LIBVIRT_DETACH_ISO")
                    .retryable(LibvirtErrorHandler.isRetryable(e))
                    .build());
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> addDisk(VmDiskChangeRequest request) {
    return deviceOperation(
        "Disk add",
        request.vmId(),
        (connection, domain) -> {
          String poolName = request.storageName() == null ? "default" : request.storageName();
          String volName = diskVolumeName(request.vmId(), request.slot());
          String path =
              createDiskVolume(connection, request.vmId(), poolName, volName, request.sizeMb());
          if (path == null) {
            throw new IllegalStateException("Failed to create the disk in pool " + poolName);
          }
          try {
            domain.attachDeviceFlags(
                LibvirtDeviceXml.disk(path, LibvirtXmlBuilder.diskDevice(request.slot())),
                deviceFlags(domain));
          } catch (LibvirtException e) {
            deleteDiskVolume(connection, poolName, volName);
            throw e;
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> removeDisk(VmDiskChangeRequest request) {
    return deviceOperation(
        "Disk removal",
        request.vmId(),
        (connection, domain) -> {
          if (request.slot() == 0) {
            throw new IllegalArgumentException("The boot disk cannot be removed");
          }
          Optional<String> disk =
              LibvirtDeviceXml.findDisk(
                  domain.getXMLDesc(0), LibvirtXmlBuilder.diskDevice(request.slot()));
          if (disk.isEmpty()) {
            return;
          }
          domain.detachDeviceFlags(disk.get(), deviceFlags(domain));
          Optional<String> path = LibvirtDeviceXml.sourceFile(disk.get());
          if (path.isPresent()) {
            connection.storageVolLookupByPath(path.get()).delete(0);
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> addNic(VmNicChangeRequest request) {
    return deviceOperation(
        "Network card add",
        request.vmId(),
        (connection, domain) ->
            domain.attachDeviceFlags(
                LibvirtDeviceXml.nic(request.attachment()), deviceFlags(domain)));
  }

  @Override
  public CompletableFuture<VmOperationResult> removeNic(VmNicChangeRequest request) {
    return deviceOperation(
        "Network card removal",
        request.vmId(),
        (connection, domain) -> {
          Optional<String> nic =
              LibvirtDeviceXml.findNic(
                  domain.getXMLDesc(0),
                  request.macAddress(),
                  request.position(),
                  request.nicCount());
          if (nic.isPresent()) {
            domain.detachDeviceFlags(nic.get(), deviceFlags(domain));
          }
        });
  }

  private interface DeviceChange {
    void apply(Connect connection, Domain domain) throws LibvirtException;
  }

  /** A stopped domain has no live devices to change. */
  @Override
  public CompletableFuture<VmOperationResult> addDevice(VmDeviceRequest request) {
    return deviceOperation(
        "Device add",
        request.vmId(),
        (connection, domain) -> {
          // An earlier attempt may have added it.
          if (LibvirtDeviceXml.findHostDevice(
                  domain.getXMLDesc(VIR_DOMAIN_XML_INACTIVE),
                  request.device(),
                  LibvirtHardware.usb(connection))
              .isEmpty()) {
            domain.attachDeviceFlags(
                LibvirtDeviceXml.hostDevices(connection, List.of(request.device())).getFirst(),
                deviceFlags(domain));
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> removeDevice(VmDeviceRequest request) {
    return deviceOperation(
        "Device removal",
        request.vmId(),
        (connection, domain) -> {
          List<LibvirtUsb> usb = LibvirtHardware.usb(connection);
          // The running VM describes a USB device otherwise than its stored configuration.
          if (domain.isActive() == 1) {
            detach(domain, request.device(), usb, 0, VIR_DOMAIN_AFFECT_LIVE);
          }
          detach(domain, request.device(), usb, VIR_DOMAIN_XML_INACTIVE, VIR_DOMAIN_AFFECT_CONFIG);
        });
  }

  private static void detach(
      Domain domain, AttachedDevice device, List<LibvirtUsb> usb, int description, int flags)
      throws LibvirtException {
    Optional<String> element =
        LibvirtDeviceXml.findHostDevice(domain.getXMLDesc(description), device, usb);
    if (element.isPresent()) {
      domain.detachDeviceFlags(element.get(), flags);
    }
  }

  private static int deviceFlags(Domain domain) throws LibvirtException {
    return domain.isActive() == 1
        ? VIR_DOMAIN_AFFECT_LIVE | VIR_DOMAIN_AFFECT_CONFIG
        : VIR_DOMAIN_AFFECT_CONFIG;
  }

  private CompletableFuture<VmOperationResult> deviceOperation(
      String what, UUID vmId, DeviceChange change) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            UUID nodeId = findNodeForVm(vmId);
            if (nodeId == null) {
              return VmOperationResult.failure("VM not found on any node");
            }
            Connect connection = multiNodeManager.getConnection(nodeId);
            change.apply(connection, connection.domainLookupByUUIDString(vmId.toString()));
            return VmOperationResult.success(null);
          } catch (Exception e) {
            logger.warn("{} failed on VM {}: {}", what, vmId, e.getMessage());
            return VmOperationResult.failure(what + " failed: " + e.getMessage());
          }
        });
  }

  @Override
  public CompletableFuture<VmTemplateExportResult> cloneVmAsTemplate(
      VmTemplateExportRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          StoragePool pool = null;
          try {
            Domain domain = null;
            for (NodeEntity node : multiNodeManager.getAllNodes()) {
              try {
                Connect connection = multiNodeManager.getConnection(node.getId());
                try {
                  domain = connection.domainLookupByName(request.externalVmId());
                  if (domain != null) {
                    break;
                  }
                } catch (LibvirtException e) {
                  logger.debug(
                      "Domain {} not on node {}: {}",
                      request.externalVmId(),
                      node.getName(),
                      e.getMessage());
                }
              } catch (LibvirtException e) {
                logger.warn("Connection failed for node {}: {}", node.getName(), e.getMessage());
              }
            }
            if (domain == null) {
              return VmTemplateExportResult.failure(
                  ProviderError.builder()
                      .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                      .message("Domain not found: " + request.externalVmId())
                      .providerErrorCode("DOMAIN_NOT_FOUND")
                      .retryable(false)
                      .build());
            }
            Connect conn = domain.getConnect();
            pool = conn.storagePoolLookupByName("default");
            if (pool.isActive() == 0) {
              pool.create(0);
            }
            String poolPath = poolTargetPath(pool);
            String src = extractFirstDiskSourceFile(domain.getXMLDesc(0));
            if (src == null || src.isBlank()) {
              return VmTemplateExportResult.failure(
                  ProviderError.builder()
                      .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                      .message("Could not resolve VM disk path from domain XML")
                      .providerErrorCode("NO_DISK_SOURCE")
                      .retryable(false)
                      .build());
            }
            String dest = resolveStoragePath(poolPath, request.destinationRelativePath());
            if (!runQemuImgConvert(src, dest)) {
              return VmTemplateExportResult.failure(
                  ProviderError.builder()
                      .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                      .message("qemu-img convert failed")
                      .providerErrorCode("QEMU_IMG_CONVERT")
                      .retryable(true)
                      .build());
            }
            long size = Files.size(Path.of(dest));
            return VmTemplateExportResult.success(dest, size, Map.of("format", "qcow2"));
          } catch (Exception e) {
            logger.error("cloneVmAsTemplate failed: {}", e.getMessage(), e);
            return VmTemplateExportResult.failure(
                ProviderError.builder()
                    .code(ProviderError.ErrorCode.PROVIDER_ERROR)
                    .message(e.getMessage())
                    .providerErrorCode("EXPORT_FAILED")
                    .retryable(false)
                    .build());
          } finally {
            if (pool != null) {
              try {
                pool.free();
              } catch (LibvirtException e) {
                logger.warn("Error freeing pool: {}", e.getMessage());
              }
            }
          }
        });
  }

  @Override
  public CompletableFuture<ValidationResult> validateVmSpec(String spec) {
    logger.debug("Validating VM spec for Libvirt provider {}", providerId);

    return CompletableFuture.supplyAsync(
        () -> {
          List<String> errors = new ArrayList<>();

          // For now, just check if spec is a valid JSON string
          // In a real implementation, we would parse the JSON and validate the structure
          if (spec == null || spec.trim().isEmpty()) {
            errors.add("VM spec cannot be null or empty");
          } else {
            try {
              // Simple JSON validation
              if (!spec.trim().startsWith("{") || !spec.trim().endsWith("}")) {
                errors.add("VM spec must be a valid JSON object");
              }
            } catch (Exception e) {
              errors.add("VM spec is not valid JSON: " + e.getMessage());
            }
          }

          boolean valid = errors.isEmpty();
          if (valid) {
            logger.debug("VM spec validation passed for Libvirt provider {}", providerId);
          } else {
            logger.debug(
                "VM spec validation failed for Libvirt provider {}: {}", providerId, errors);
          }

          return ValidationResult.builder().valid(valid).errors(errors).build();
        });
  }

  /**
   * Converts Libvirt Domain to VmInfo.
   *
   * @param domain The Libvirt domain
   * @return VmInfo object
   * @throws LibvirtException if domain info cannot be retrieved
   */
  private VmInfo getVmInfoFromDomain(Domain domain) throws LibvirtException {
    DomainInfo info = domain.getInfo();

    // Map Libvirt state to VmStatus and VmPowerState
    VmStatus status = mapLibvirtStateToVmStatus(info.state);
    VmPowerState powerState = mapLibvirtStateToPowerState(info.state);

    // Get IP addresses from domain interfaces
    List<String> ipAddresses = getDomainIpAddresses(domain);

    // Get hostname from domain metadata
    String hostname = domain.getConnect().getHostName();

    return new VmInfo(
        domain.getName(),
        status,
        powerState,
        ipAddresses,
        hostname,
        null, // resourceUsage - not available from basic domain info
        Map.of(
            "libvirtDomainId", domain.getID() > 0 ? String.valueOf(domain.getID()) : "",
            "libvirtState", String.valueOf(info.state),
            "libvirtCpuTime", String.valueOf(info.cpuTime),
            "libvirtMaxMem", String.valueOf(info.maxMem),
            "libvirtMemory", String.valueOf(info.memory)),
        Instant.now());
  }

  /**
   * Maps Libvirt domain state to VmStatus.
   *
   * @param state The Libvirt domain state bitmask
   * @return Corresponding VmStatus
   */
  private VmStatus mapLibvirtStateToVmStatus(DomainInfo.DomainState state) {
    // Libvirt state is a bitmask:
    // VIR_DOMAIN_NOSTATE = 0
    // VIR_DOMAIN_RUNNING = 1
    // VIR_DOMAIN_BLOCKED = 2
    // VIR_DOMAIN_PAUSED = 3
    // VIR_DOMAIN_SHUTDOWN = 4
    // VIR_DOMAIN_SHUTOFF = 5
    // VIR_DOMAIN_CRASHED = 6
    // VIR_DOMAIN_PMSUSPENDED = 7
    return switch (state) {
      case VIR_DOMAIN_RUNNING -> VmStatus.ACTIVE;
      case VIR_DOMAIN_PAUSED -> VmStatus.SUSPENDED;
      case VIR_DOMAIN_SHUTOFF -> VmStatus.STOPPED;
      default -> VmStatus.ERROR;
    };
  }

  /**
   * Maps Libvirt domain state to VmPowerState.
   *
   * @param state The Libvirt domain state bitmask
   * @return Corresponding VmPowerState
   */
  private VmPowerState mapLibvirtStateToPowerState(DomainInfo.DomainState state) {
    return switch (state) {
      case VIR_DOMAIN_RUNNING -> VmPowerState.ON;
      case VIR_DOMAIN_PAUSED -> VmPowerState.SUSPENDED;
      default -> VmPowerState.OFF;
    };
  }

  /**
   * Extracts IP addresses from domain network interfaces.
   *
   * @param domain The Libvirt domain
   * @return List of IP addresses
   * @throws LibvirtException if interface info cannot be retrieved
   */
  private List<String> getDomainIpAddresses(Domain domain) throws LibvirtException {
    List<String> ipAddresses = new ArrayList<>();

    try {
      Collection<DomainInterface> interfaces =
          domain.interfaceAddresses(0, 0); // VIR_DOMAIN_INTERFACE_ADDRESSES_SRC_LEASE = 0

      for (DomainInterface iface : interfaces) {
        // Skip IP address extraction for now due to API differences
      }
    } catch (LibvirtException e) {
      // Interface addresses may not be available for all VMs
      logger.debug(
          "Could not get interface addresses for VM {}: {}", domain.getName(), e.getMessage());
    }

    return ipAddresses;
  }

  /**
   * Extracts hostname from domain metadata XML.
   *
   * @param metadata The metadata XML string
   * @return Extracted hostname or null
   */
  private String extractHostnameFromMetadata(String metadata) {
    // Simple parsing - in production, use proper XML parser
    if (metadata != null && metadata.contains("<hostname>")) {
      int start = metadata.indexOf("<hostname>") + 10;
      int end = metadata.indexOf("</hostname>");
      if (start > 0 && end > start) {
        return metadata.substring(start, end);
      }
    }
    return null;
  }

  /**
   * Finds the node where a VM is located. First checks the in-memory mapping, then searches all
   * nodes.
   *
   * @param vmId The VM UUID
   * @return The node ID where the VM is located, or null if not found
   */
  private UUID findNodeForVm(UUID vmId) {
    synchronized (vmToNodeMapping) {
      UUID cachedNodeId = vmToNodeMapping.get(vmId);
      if (cachedNodeId != null && isOn(cachedNodeId, vmId)) {
        return cachedNodeId;
      }
    }

    List<NodeEntity> nodes = multiNodeManager.getAllNodes();
    for (NodeEntity node : nodes) {
      try {
        Connect connection = multiNodeManager.getConnection(node.getId());
        Domain domain = connection.domainLookupByUUIDString(vmId.toString());
        if (domain != null) {
          synchronized (vmToNodeMapping) {
            vmToNodeMapping.put(vmId, node.getId());
          }
          return node.getId();
        }
      } catch (LibvirtException e) {
        logger.debug("VM {} not found on node {}", vmId, node.getName());
      }
    }

    return null;
  }

  @Override
  public CompletableFuture<VmConsoleConnectionInfo> getConsoleConnection(VmConsoleRequest request) {
    return CompletableFuture.supplyAsync(
        () -> {
          UUID resolvedNodeId = request.nodeId();
          if (resolvedNodeId == null) {
            resolvedNodeId = findNodeForVm(request.vmId());
          }
          if (resolvedNodeId == null) {
            throw new IllegalStateException("Could not resolve hypervisor node for VM console");
          }
          final UUID nodeId = resolvedNodeId;
          NodeEntity node =
              multiNodeManager.getAllNodes().stream()
                  .filter(n -> n.getId().equals(nodeId))
                  .findFirst()
                  .orElseThrow(
                      () -> new IllegalStateException("Node not found for libvirt console"));
          String host =
              node.getIpAddresses() != null && !node.getIpAddresses().isEmpty()
                  ? node.getIpAddresses().getFirst()
                  : node.getName();
          Connect connection;
          try {
            connection = multiNodeManager.getConnection(nodeId);
          } catch (LibvirtException e) {
            throw new IllegalStateException("Failed to connect to libvirt: " + e.getMessage(), e);
          }
          Domain domain;
          try {
            domain = lookupDomain(connection, request.externalId(), request.vmId());
          } catch (LibvirtException e) {
            throw new IllegalStateException("Domain not found for console: " + e.getMessage(), e);
          }
          try {
            String xml = domain.getXMLDesc(0);
            return parseGraphicsFromXml(xml, host);
          } catch (LibvirtException e) {
            throw new IllegalStateException(
                "Failed to read domain XML for console: " + e.getMessage(), e);
          }
        });
  }

  private static Domain lookupDomain(Connect connection, String externalId, UUID vmId)
      throws LibvirtException {
    if (externalId != null && !externalId.isBlank()) {
      try {
        return connection.domainLookupByUUIDString(externalId);
      } catch (LibvirtException ignored) {
        // try as name
      }
      try {
        return connection.domainLookupByName(externalId);
      } catch (LibvirtException e) {
        logger.debug("domainLookup by externalId failed: {}", e.getMessage());
      }
    }
    return connection.domainLookupByUUIDString(vmId.toString());
  }

  private static final Pattern GRAPHICS_TYPE_ATTR =
      Pattern.compile("type=['\"](vnc|spice)['\"]", Pattern.CASE_INSENSITIVE);
  private static final Pattern GRAPHICS_PORT_ATTR =
      Pattern.compile("port=['\"](-?\\d+)['\"]", Pattern.CASE_INSENSITIVE);
  private static final Pattern GRAPHICS_AUTOPORT_ATTR =
      Pattern.compile("autoport=['\"](yes|no)['\"]", Pattern.CASE_INSENSITIVE);
  private static final Pattern GRAPHICS_LISTEN_ATTR =
      Pattern.compile("listen=['\"]([^'\"]*)['\"]", Pattern.CASE_INSENSITIVE);
  private static final Pattern GRAPHICS_LISTEN_CHILD_ADDRESS =
      Pattern.compile("<listen\\s[^>]*address=['\"]([^'\"]+)['\"]", Pattern.CASE_INSENSITIVE);

  private static int indexOfIgnoreCase(String haystack, String needle) {
    return indexOfIgnoreCase(haystack, needle, 0);
  }

  private static int indexOfIgnoreCase(String haystack, String needle, int fromIndex) {
    return haystack.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT), fromIndex);
  }

  /**
   * First {@code <graphics>...</graphics>} or self-closing {@code <graphics .../>} starting at
   * {@code start}. Quote-aware so nested {@code <listen/>} does not truncate the block early.
   */
  private static String extractGraphicsBlockFrom(String xml, int start) {
    int i = start + "<graphics".length();
    boolean inSingle = false;
    boolean inDouble = false;
    while (i < xml.length()) {
      char c = xml.charAt(i);
      if (c == '\'' && !inDouble) {
        inSingle = !inSingle;
      } else if (c == '"' && !inSingle) {
        inDouble = !inDouble;
      } else if (!inSingle && !inDouble) {
        if (c == '/' && i + 1 < xml.length() && xml.charAt(i + 1) == '>') {
          return xml.substring(start, i + 2);
        }
        if (c == '>') {
          int close = indexOfIgnoreCase(xml, "</graphics>", i);
          if (close < 0) {
            return xml.substring(start, i + 1);
          }
          return xml.substring(start, close + "</graphics>".length());
        }
      }
      i++;
    }
    return null;
  }

  private static VmConsoleConnectionInfo parseGraphicsFromXml(String xml, String hypervisorHost) {
    int search = 0;
    while (search < xml.length()) {
      int gStart = indexOfIgnoreCase(xml, "<graphics", search);
      if (gStart < 0) {
        throw new IllegalStateException("No VNC/SPICE graphics device found in domain XML");
      }
      String block = extractGraphicsBlockFrom(xml, gStart);
      if (block == null) {
        search = gStart + 1;
        continue;
      }
      Matcher typeM = GRAPHICS_TYPE_ATTR.matcher(block);
      if (!typeM.find()) {
        search = gStart + 1;
        continue;
      }
      String gType = typeM.group(1).toLowerCase(Locale.ROOT);
      VmConsoleType consoleType = "spice".equals(gType) ? VmConsoleType.SPICE : VmConsoleType.VNC;

      Matcher portM = GRAPHICS_PORT_ATTR.matcher(block);
      int port = -1;
      if (portM.find()) {
        port = Integer.parseInt(portM.group(1));
      }
      Matcher autoM = GRAPHICS_AUTOPORT_ATTR.matcher(block);
      boolean autoport = !autoM.find() || "yes".equalsIgnoreCase(autoM.group(1));
      if (port <= 0 && autoport) {
        throw new IllegalStateException(
            "VM uses autoport without a fixed graphics port; start the VM or assign a fixed VNC/SPICE port");
      }
      if (port <= 0) {
        port = 5900;
      }

      String listenAddr = null;
      Matcher childListen = GRAPHICS_LISTEN_CHILD_ADDRESS.matcher(block);
      if (childListen.find()) {
        listenAddr = childListen.group(1).trim();
      } else {
        Matcher listenM = GRAPHICS_LISTEN_ATTR.matcher(block);
        if (listenM.find()) {
          listenAddr = listenM.group(1).trim();
        }
      }

      String connectHost = resolveConsoleConnectHost(hypervisorHost, listenAddr, port);
      return new VmConsoleConnectionInfo(consoleType, connectHost, port, null, false, null);
    }
    throw new IllegalStateException("No VNC/SPICE graphics device found in domain XML");
  }

  /**
   * Qemu binds VNC/SPICE to {@code listenAddr}. Remote console-proxy must use a host where that
   * port is reachable.
   */
  private static String resolveConsoleConnectHost(
      String hypervisorHost, String listenAddr, int port) {
    if (listenAddr == null || listenAddr.isEmpty()) {
      return hypervisorHost;
    }
    String a = listenAddr.toLowerCase(Locale.ROOT);
    if ("0.0.0.0".equals(a) || "::".equals(a) || "[::]".equals(a)) {
      return hypervisorHost;
    }
    if ("127.0.0.1".equals(a) || "::1".equals(a) || "localhost".equals(a)) {
      throw new IllegalStateException(
          "VM graphics listens only on loopback ("
              + listenAddr
              + ":"
              + port
              + "). "
              + "A remote console-proxy cannot reach that address. "
              + "Reconfigure the VM to listen on all interfaces or on the hypervisor's reachable IP "
              + "(e.g. `virsh edit <name>`: on the <graphics> line set listen='0.0.0.0' or the node IP), "
              + "ensure the VM is running, and open the VNC port in the hypervisor firewall.");
    }
    return listenAddr;
  }

  /** Closes all open connections to Libvirt. */
  public void close() {
    multiNodeManager.closeAll();
  }

  // ── Guest customization — QGA queries ────────────────────────────────────

  @Override
  public CompletableFuture<GuestAgentInfo> queryGuestAgent(String externalVmId) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Domain domain = findDomainByExternalId(externalVmId);
            if (domain == null) {
              logger.debug("queryGuestAgent: domain not found for externalId={}", externalVmId);
              return GuestAgentInfo.unreachable();
            }

            // Query hostname via QGA
            String hostnameResult =
                domain.qemuAgentCommand("{\"execute\":\"guest-get-host-name\"}", 10, 0);
            if (hostnameResult == null || hostnameResult.isBlank()) {
              return GuestAgentInfo.unreachable();
            }

            // Parse {"return":{"host-name":"..."}}
            String hostname = extractJsonStringField(hostnameResult, "host-name");

            // Query IP addresses via QGA
            List<String> ips = new ArrayList<>();
            try {
              String ifaceResult =
                  domain.qemuAgentCommand("{\"execute\":\"guest-network-get-interfaces\"}", 10, 0);
              ips = parseGuestNetworkInterfaces(ifaceResult);
            } catch (Exception e) {
              logger.debug(
                  "Could not get guest interfaces for {}: {}", externalVmId, e.getMessage());
            }

            // Query cloud-init status (Linux only)
            String cloudInitStatus = null;
            try {
              String ciResult =
                  domain.qemuAgentCommand(
                      "{\"execute\":\"guest-exec\",\"arguments\":{\"path\":\"/usr/bin/cloud-init\","
                          + "\"arg\":[\"status\",\"--long\"],\"capture-output\":true}}",
                      30,
                      0);
              // Extract PID and poll result
              cloudInitStatus = pollGuestExecOutput(domain, ciResult);
            } catch (Exception e) {
              logger.debug(
                  "cloud-init status query failed for {}: {}", externalVmId, e.getMessage());
            }

            return new GuestAgentInfo(ips, hostname, cloudInitStatus, true);

          } catch (LibvirtException e) {
            logger.debug("QGA query failed for {}: {}", externalVmId, e.getMessage());
            return GuestAgentInfo.unreachable();
          }
        });
  }

  @Override
  public CompletableFuture<VmOperationResult> detachCustomizationSeed(
      String externalVmId, String seedIsoPath) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            Domain domain = findDomainByExternalId(externalVmId);
            if (domain == null) {
              return VmOperationResult.failure("Domain not found: " + externalVmId);
            }
            // Eject the CD-ROM at sdb (customization seed slot)
            String ejectXml =
                "<disk type='file' device='cdrom'>"
                    + "<driver name='qemu' type='raw'/>"
                    + "<target dev='sdb' bus='sata'/>"
                    + "<readonly/>"
                    + "</disk>";
            // VIR_DOMAIN_DEVICE_MODIFY_LIVE | VIR_DOMAIN_DEVICE_MODIFY_CONFIG = 3
            domain.updateDeviceFlags(ejectXml, 3);
            logger.info("Detached customization seed CD-ROM from VM {}", externalVmId);
            // Delete the ISO file
            try {
              Files.deleteIfExists(Path.of(seedIsoPath));
            } catch (Exception e) {
              logger.warn("Failed to delete seed ISO {}: {}", seedIsoPath, e.getMessage());
            }
            return new VmOperationResult(
                VmOperationResult.ResultType.SUCCESS, null, "Seed detached", null);
          } catch (LibvirtException e) {
            logger.warn("Failed to detach seed from {}: {}", externalVmId, e.getMessage());
            return VmOperationResult.failure(e.getMessage());
          }
        });
  }

  /** Another worker, or an administrator, may have moved the VM since. */
  private boolean isOn(UUID nodeId, UUID vmId) {
    try {
      return multiNodeManager.getConnection(nodeId).domainLookupByUUIDString(vmId.toString())
          != null;
    } catch (LibvirtException e) {
      return false;
    }
  }

  /** Connections of one move, which are closed with it. */
  private final class MoveHosts implements LibvirtVmMoves.Hosts, AutoCloseable {
    private final Map<UUID, Connect> open = new ConcurrentHashMap<>();

    @Override
    public LibvirtMoveHost open(UUID nodeId) throws LibvirtException {
      Connect connection = open.get(nodeId);
      if (connection == null || !connection.isConnected()) {
        connection = multiNodeManager.open(nodeId);
        open.put(nodeId, connection);
      }
      return new ConnectedLibvirtHost(connection);
    }

    @Override
    public void close() {
      for (Connect connection : open.values()) {
        try {
          connection.close();
        } catch (LibvirtException e) {
          logger.debug("Closing a connection failed: {}", e.getMessage());
        }
      }
    }
  }

  private UUID requireNodeOf(UUID vmId, MoveHosts hosts) {
    for (NodeEntity node : multiNodeManager.getAllNodes()) {
      try {
        if (hosts.open(node.getId()).domain(vmId).isPresent()) {
          return node.getId();
        }
      } catch (LibvirtException | RuntimeException e) {
        logger.debug("Node {} was not asked for VM {}: {}", node.getName(), vmId, e.getMessage());
      }
    }
    throw new IllegalStateException("The VM is on no server that answers");
  }

  @Override
  public CompletableFuture<VmMoveCheck> checkMove(VmMoveCheckRequest request) {
    try (MoveHosts hosts = new MoveHosts()) {
      return CompletableFuture.completedFuture(
          new LibvirtVmMoves(hosts, MOVE_POLL_INTERVAL)
              .check(request.vmId(), requireNodeOf(request.vmId(), hosts), request.targets()));
    } catch (LibvirtException | RuntimeException e) {
      logger.warn("Failed to check a move of VM {}: {}", request.vmId(), e.getMessage());
      return CompletableFuture.completedFuture(
          VmMoveCheck.impossible("Libvirt could not be asked: " + e.getMessage()));
    }
  }

  @Override
  public CompletableFuture<VmMoveResult> moveVm(VmMoveRequest request) {
    logger.info("Moving VM {} on Libvirt provider {}", request.vmId(), providerId);
    try (MoveHosts hosts = new MoveHosts()) {
      return CompletableFuture.completedFuture(
          new LibvirtVmMoves(hosts, MOVE_POLL_INTERVAL)
              .move(
                  request.resumed()
                      ? request
                      : request.from(requireNodeOf(request.vmId(), hosts))));
    } catch (LibvirtException | RuntimeException e) {
      logger.error("Failed to move VM {}: {}", request.vmId(), e.getMessage(), e);
      return CompletableFuture.completedFuture(VmMoveResult.failed(null, e.getMessage()));
    }
  }

  private Domain findDomainByExternalId(String externalVmId) {
    for (NodeEntity node : multiNodeManager.getAllNodes()) {
      try {
        Connect conn = multiNodeManager.getConnection(node.getId());
        Domain d = conn.domainLookupByName(externalVmId);
        if (d != null) return d;
      } catch (LibvirtException ignored) {
      }
    }
    return null;
  }

  private static String extractJsonStringField(String json, String fieldName) {
    String pattern = "\"" + fieldName + "\":\"";
    int start = json.indexOf(pattern);
    if (start < 0) return null;
    start += pattern.length();
    int end = json.indexOf('"', start);
    return end > start ? json.substring(start, end) : null;
  }

  private static List<String> parseGuestNetworkInterfaces(String json) {
    List<String> ips = new ArrayList<>();
    if (json == null) return ips;
    int idx = 0;
    while ((idx = json.indexOf("\"ip-address\":\"", idx)) >= 0) {
      idx += "\"ip-address\":\"".length();
      int end = json.indexOf('"', idx);
      if (end > idx) {
        String ip = json.substring(idx, end);
        if (!ip.startsWith("127.") && !ip.equals("::1")) {
          ips.add(ip);
        }
      }
      idx = end + 1;
    }
    return ips;
  }

  private String pollGuestExecOutput(Domain domain, String execResult) {
    try {
      String pidStr = extractJsonStringField(execResult, "pid");
      if (pidStr == null) return null;
      int pid = Integer.parseInt(pidStr);
      // Poll for up to 10 seconds
      for (int i = 0; i < 10; i++) {
        Thread.sleep(1000);
        String statusResult =
            domain.qemuAgentCommand(
                "{\"execute\":\"guest-exec-status\",\"arguments\":{\"pid\":" + pid + "}}", 10, 0);
        if (statusResult != null && statusResult.contains("\"exited\":true")) {
          String encoded = extractJsonStringField(statusResult, "out-data");
          if (encoded != null) {
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
          }
          return statusResult;
        }
      }
    } catch (Exception ignored) {
    }
    return null;
  }
}
