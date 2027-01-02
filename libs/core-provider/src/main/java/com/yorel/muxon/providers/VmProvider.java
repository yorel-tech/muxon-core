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
package com.yorel.muxon.providers;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Core provider interface for VM orchestration. This SPI defines the contract between orchestrator
 * and infrastructure providers.
 */
public interface VmProvider {

  /** Get the unique identifier for this provider */
  String id();

  /** Get a human-readable description of this provider */
  String description();

  /**
   * Create a new VM instance
   *
   * @param request VM creation request with spec and placement hints
   * @return CompletableFuture with creation result
   */
  CompletableFuture<VmCreationResult> createVm(VmCreationRequest request);

  /**
   * Delete an existing VM
   *
   * @param request VM deletion request
   * @return CompletableFuture with deletion result
   */
  CompletableFuture<VmDeletionResult> deleteVm(VmDeletionRequest request);

  /**
   * Start a stopped VM
   *
   * @param request VM operation request
   * @return CompletableFuture with operation result
   */
  CompletableFuture<VmOperationResult> startVm(VmOperationRequest request);

  /**
   * Stop a running VM
   *
   * @param request VM operation request
   * @return CompletableFuture with operation result
   */
  CompletableFuture<VmOperationResult> stopVm(VmOperationRequest request);

  /**
   * Restart a VM
   *
   * @param request VM operation request
   * @return CompletableFuture with operation result
   */
  CompletableFuture<VmOperationResult> restartVm(VmOperationRequest request);

  /**
   * Suspend a VM (preserve state to disk)
   *
   * @param request VM operation request
   * @return CompletableFuture with operation result
   */
  CompletableFuture<VmOperationResult> suspendVm(VmOperationRequest request);

  /**
   * Resume a suspended VM
   *
   * @param request VM operation request
   * @return CompletableFuture with operation result
   */
  CompletableFuture<VmOperationResult> resumeVm(VmOperationRequest request);

  /**
   * Get VM status and details
   *
   * @param externalVmId Provider's VM ID
   * @return CompletableFuture with optional VM info
   */
  CompletableFuture<Optional<VmInfo>> getVmInfo(String externalVmId);

  /**
   * List all VMs managed by this provider
   *
   * @param request VM list request
   * @return CompletableFuture with list of VM info
   */
  CompletableFuture<List<VmInfo>> listVms(VmListRequest request);

  /**
   * Get provider capabilities and available resources
   *
   * @return CompletableFuture with provider capabilities
   */
  CompletableFuture<ProviderCapabilities> getCapabilities();

  /**
   * Validate VM specification against provider capabilities
   *
   * @param spec VM specification to validate
   * @return CompletableFuture with validation result
   */
  CompletableFuture<ValidationResult> validateVmSpec(String spec);

  /**
   * Adds an empty disk to a running or stopped VM. A failed call leaves the VM as it was. The
   * result of a successful change may name the VM's node in {@code
   * vmInfo().metadata().get("node")}.
   */
  default CompletableFuture<VmOperationResult> addDisk(VmDiskChangeRequest request) {
    return unsupportedDeviceChange();
  }

  /** Removes a disk and deletes its data. Succeeds when the VM no longer has the disk. */
  default CompletableFuture<VmOperationResult> removeDisk(VmDiskChangeRequest request) {
    return unsupportedDeviceChange();
  }

  /** Adds a network card to a running or stopped VM. A failed call leaves the VM as it was. */
  default CompletableFuture<VmOperationResult> addNic(VmNicChangeRequest request) {
    return unsupportedDeviceChange();
  }

  /** Removes a network card. Succeeds when the VM no longer has the card. */
  default CompletableFuture<VmOperationResult> removeNic(VmNicChangeRequest request) {
    return unsupportedDeviceChange();
  }

  /**
   * Passes a device of the server through to a VM: USB to a running or stopped one, PCI to a
   * stopped one. A failed call leaves the VM as it was. The result of a successful one says in its
   * metadata which {@link VmDeviceRequest#NUMBER} the device got.
   */
  default CompletableFuture<VmOperationResult> addDevice(VmDeviceRequest request) {
    return unsupportedDeviceChange();
  }

  /** Takes a passed-through device away. Succeeds when the VM no longer has it. */
  default CompletableFuture<VmOperationResult> removeDevice(VmDeviceRequest request) {
    return unsupportedDeviceChange();
  }

  private static CompletableFuture<VmOperationResult> unsupportedDeviceChange() {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure(
            "This provider cannot change a VM's disks, network cards or devices"));
  }

  /** Change the CPUs, memory or disk sizes of an existing VM. */
  default CompletableFuture<VmResizeResult> resizeVm(VmResizeRequest request) {
    return CompletableFuture.completedFuture(
        VmResizeResult.failure("Resize is not supported by this provider"));
  }

  /**
   * Sets how much of its server the VM gets when others want it too. Works on running and stopped
   * VMs, and keeps what is not part of the tuning.
   */
  default CompletableFuture<VmOperationResult> tuneVm(
      UUID vmId, String externalVmId, VmTuning tuning) {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("This provider cannot give VMs a part of their server"));
  }

  /**
   * Says on the hypervisor that Muxon manages the VM, for those who work there. Keeps what others
   * wrote. Doing it twice changes nothing.
   */
  default CompletableFuture<VmOperationResult> markVm(UUID vmId, String externalVmId) {
    return CompletableFuture.completedFuture(VmOperationResult.success(null));
  }

  /** Take a snapshot of the VM's disks and, when asked, its memory. */
  default CompletableFuture<VmOperationResult> createSnapshot(VmSnapshotRequest request) {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("Snapshots are not supported by this provider"));
  }

  /** Delete a snapshot. Succeeds when the VM has no snapshot of that name. */
  default CompletableFuture<VmOperationResult> deleteSnapshot(VmSnapshotRequest request) {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("Snapshots are not supported by this provider"));
  }

  /**
   * Return the VM to a snapshot. The result's {@code vmInfo} gives the power state the VM is left
   * in: running when the snapshot holds memory, otherwise stopped.
   */
  default CompletableFuture<VmOperationResult> revertSnapshot(VmSnapshotRequest request) {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("Snapshots are not supported by this provider"));
  }

  /** Says what keeps a VM from moving to other nodes. Changes nothing. */
  default CompletableFuture<VmMoveCheck> checkMove(VmMoveCheckRequest request) {
    return CompletableFuture.completedFuture(
        VmMoveCheck.impossible("This provider cannot move VMs"));
  }

  /**
   * Moves a VM to another node. A running VM keeps running, and a stopped one stays stopped. When
   * the move fails or is cancelled, the VM stays where it was. The driver never skips a safety
   * check of the hypervisor.
   */
  default CompletableFuture<VmMoveResult> moveVm(VmMoveRequest request) {
    return CompletableFuture.completedFuture(
        VmMoveResult.failed(null, "This provider cannot move VMs"));
  }

  /** Attach an ISO (file path on provider storage) to a running or defined VM. */
  CompletableFuture<VmOperationResult> attachIso(VmIsoAttachProviderRequest request);

  /** Detach a CD-ROM device by guest target name (e.g. sdc). */
  CompletableFuture<VmOperationResult> detachIso(VmIsoDetachProviderRequest request);

  /** Clone VM storage to a template file at the given provider-relative path. */
  CompletableFuture<VmTemplateExportResult> cloneVmAsTemplate(VmTemplateExportRequest request);

  /** Resolve hypervisor console endpoint for a running VM (VNC/SPICE). */
  default CompletableFuture<VmConsoleConnectionInfo> getConsoleConnection(
      VmConsoleRequest request) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Console is not supported for this provider"));
  }

  /**
   * Query the QEMU guest agent channel for the VM's current IP addresses, hostname, and (Linux
   * only) the cloud-init status JSON.
   *
   * <p>Returns {@link GuestAgentInfo#unreachable()} when the guest agent has not yet started rather
   * than throwing, so callers can poll until the agent is available.
   *
   * @param externalVmId Provider-assigned VM ID.
   */
  default CompletableFuture<GuestAgentInfo> queryGuestAgent(String externalVmId) {
    return CompletableFuture.completedFuture(GuestAgentInfo.unreachable());
  }

  /**
   * Detach and eject the customization seed CD-ROM from the VM, then delete the backing ISO file.
   * Called once the guest customization phase reaches {@code COMPLETE} or {@code FAILED}.
   *
   * @param externalVmId Provider-assigned VM ID.
   * @param seedIsoPath Absolute path of the seed ISO to delete after detach.
   */
  default CompletableFuture<VmOperationResult> detachCustomizationSeed(
      String externalVmId, String seedIsoPath) {
    return CompletableFuture.completedFuture(
        VmOperationResult.failure("Seed detach not supported by this provider"));
  }
}
