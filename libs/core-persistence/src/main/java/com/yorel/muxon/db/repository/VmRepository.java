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
package com.yorel.muxon.db.repository;

import com.yorel.muxon.api.enums.VmStatus;
import com.yorel.muxon.db.model.VmEntity;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Repository for VM entity operations */
public interface VmRepository extends JpaRepository<VmEntity, UUID> {

  /**
   * A request can fail although the orchestrator has accepted it, when only its answer got lost.
   */
  String WITHOUT_CREATE_JOB =
      "NOT EXISTS (SELECT 1 FROM jobs j WHERE j.target_entity_id = vms.id"
          + " AND j.job_type::text IN ('VM_CREATE', 'VM_RESTORE'))";

  /** VMs that still have a seed or answer disk, so their first boot or install is unfinished. */
  List<VmEntity> findByCustomizationSeedPathIsNotNullAndExternalIdIsNotNull();

  @Query(
      "SELECT v FROM VmEntity v WHERE v.tenantDatacenterGrantId IN "
          + "(SELECT g.id FROM TenantDatacenterGrantEntity g WHERE g.tenant.id = :tenantId)")
  Page<VmEntity> findAllByTenantId(@Param("tenantId") UUID tenantId, Pageable pageable);

  @Query(
      "SELECT v FROM VmEntity v WHERE v.id = :vmId AND v.tenantDatacenterGrantId IN "
          + "(SELECT g.id FROM TenantDatacenterGrantEntity g WHERE g.tenant.id = :tenantId)")
  Optional<VmEntity> findByIdAndTenantId(
      @Param("vmId") UUID vmId, @Param("tenantId") UUID tenantId);

  /** Find VM by tenant datacenter grant */
  @Query("SELECT v FROM VmEntity v WHERE v.tenantDatacenterGrantId = :tenantDatacenterGrantId")
  Page<VmEntity> findByTenantDatacenterGrantId(UUID tenantDatacenterGrantId, Pageable pageable);

  /** A stack's VMs in any status but this one. */
  Page<VmEntity> findByStackIdAndStatusNot(UUID stackId, VmStatus status, Pageable pageable);

  /** Find VMs by status */
  Page<VmEntity> findByStatus(VmStatus status, Pageable pageable);

  /** Find VMs by status and tenant */
  @Query(
      "SELECT v FROM VmEntity v WHERE v.status = :status AND v.tenantDatacenterGrantId = :tenantDatacenterGrantId ORDER BY v.createdAt DESC")
  Page<VmEntity> findByStatusAndTenantDatacenterGrantId(
      VmStatus status, UUID tenantDatacenterGrantId, Pageable pageable);

  /** Find VM by ID */
  Optional<VmEntity> findById(UUID id);

  /** Find VM by name and tenant */
  Optional<VmEntity> findByTenantDatacenterGrantIdAndName(
      UUID tenantDatacenterGrantId, String name);

  /** Find VMs by tags */
  @Query(
      value =
          "SELECT v FROM VmEntity v WHERE v.tenantDatacenterGrantId = :tenantDatacenterGrantId AND :tag = ANY(v.tags) ORDER BY v.createdAt DESC",
      nativeQuery = true)
  Page<VmEntity> findByTenantDatacenterGrantIdAndTag(
      UUID tenantDatacenterGrantId, String tag, Pageable pageable);

  /** Find VMs by provider */
  Page<VmEntity> findByProviderId(UUID providerId, Pageable pageable);

  /** Find VM by node */
  Page<VmEntity> findByNodeId(UUID nodeId, Pageable pageable);

  /** Find VM by external ID */
  Optional<VmEntity> findByProviderIdAndExternalId(UUID providerId, String externalId);

  /** Whether a VM with another status is attached to the subnet (subnet delete guard). */
  boolean existsBySubnetIdAndStatusNot(UUID subnetId, VmStatus status);

  /** Which of the names a VM of the grant has. A deleted VM no longer holds its name. */
  default List<String> findNamesInUse(UUID grantId, Collection<String> names) {
    return findNamesInAndStatusNot(grantId, names, VmStatus.DELETED);
  }

  @Query(
      "SELECT v.name FROM VmEntity v WHERE v.tenantDatacenterGrantId = :grantId "
          + "AND v.name IN :names AND v.status <> :status ORDER BY v.name")
  List<String> findNamesInAndStatusNot(
      @Param("grantId") UUID grantId,
      @Param("names") Collection<String> names,
      @Param("status") VmStatus status);

  /**
   * Names of the VMs on these providers that have one of the ISOs in a drive, as an attached ISO or
   * as the install ISO. VMs that are deleted or were never created on the provider do not count.
   */
  @Query(
      value =
          "SELECT DISTINCT v.name FROM vms v "
              + "JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id "
              + "JOIN datacenters d ON d.id = g.datacenter_id "
              + "JOIN node_clusters c ON c.id = d.node_cluster_id "
              + "WHERE c.provider_id IN (:providerIds) "
              + "AND v.status <> 'DELETED' "
              + "AND NOT (v.status = 'ERROR' AND v.external_id IS NULL) "
              + "AND (v.install ->> 'isoItemId' IN (:itemIds) "
              + "OR EXISTS (SELECT 1 FROM unnest(v.attached_iso_item_ids) AS iso "
              + "WHERE CAST(iso AS text) IN (:itemIds))) "
              + "ORDER BY v.name",
      nativeQuery = true)
  List<String> findNamesWithIsoAttached(
      @Param("itemIds") Collection<String> itemIds,
      @Param("providerIds") Collection<UUID> providerIds);

  /** IDs on the hypervisor of the VMs that Muxon manages on this provider. */
  @Query(
      value =
          "SELECT v.external_id FROM vms v "
              + "JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id "
              + "JOIN datacenters d ON d.id = g.datacenter_id "
              + "JOIN node_clusters c ON c.id = d.node_cluster_id "
              + "WHERE c.provider_id = :providerId "
              + "AND v.status <> 'DELETED' AND v.external_id IS NOT NULL",
      nativeQuery = true)
  Set<String> findManagedExternalIds(@Param("providerId") UUID providerId);

  /** VMs that Muxon is creating on this provider and whose hypervisor ID it does not know yet. */
  @Query(
      value =
          "SELECT v.* FROM vms v "
              + "JOIN tenant_datacenter_grants g ON g.id = v.tenant_datacenter_grant_id "
              + "JOIN datacenters d ON d.id = g.datacenter_id "
              + "JOIN node_clusters c ON c.id = d.node_cluster_id "
              + "WHERE c.provider_id = :providerId AND v.external_id IS NULL "
              + "AND v.status IN ('PENDING', 'PLANNED', 'PROVISIONING')",
      nativeQuery = true)
  List<VmEntity> findBeingCreated(@Param("providerId") UUID providerId);

  /** Adopted VMs of a datacenter in any status but this one. */
  @Query(
      "SELECT v FROM VmEntity v WHERE v.adoptedAt IS NOT NULL AND v.status <> :status "
          + "AND v.tenantDatacenterGrantId IN "
          + "(SELECT g.id FROM TenantDatacenterGrantEntity g WHERE g.datacenter.id = :datacenterId) "
          + "ORDER BY v.name")
  List<VmEntity> findAdoptedByDatacenterIdAndStatusNot(
      @Param("datacenterId") UUID datacenterId, @Param("status") VmStatus status);

  /** Count VMs by tenant datacenter grant */
  long countByTenantDatacenterGrantId(UUID tenantDatacenterGrantId);

  /** Names of a grant's VMs in any status but this one. */
  @Query(
      "SELECT v.name FROM VmEntity v WHERE v.tenantDatacenterGrantId = :grantId "
          + "AND v.status <> :status ORDER BY v.name")
  List<String> findNamesByGrantIdAndStatusNot(
      @Param("grantId") UUID grantId, @Param("status") VmStatus status);

  @Modifying
  @Query("DELETE FROM VmEntity v WHERE v.tenantDatacenterGrantId = :grantId")
  void deleteAllByGrantId(@Param("grantId") UUID grantId);

  /**
   * Specs of the VMs that count against a grant's limits: all except deleted VMs and VMs that
   * failed before the provider created anything ({@code ERROR} with no external ID).
   */
  default List<String> findSpecsCountedAgainstGrant(UUID grantId) {
    return findSpecsCountedAgainstGrant(grantId, VmStatus.DELETED, VmStatus.ERROR);
  }

  // Statuses are parameters because Hibernate casts enum literals to a type named after the Java
  // class (VmStatus), which does not match the vm_status type in the schema.
  @Query(
      "SELECT COALESCE(v.reservedSpec, v.spec) FROM VmEntity v WHERE v.tenantDatacenterGrantId = :grantId "
          + "AND v.status <> :deleted AND NOT (v.status = :error AND v.externalId IS NULL)")
  List<String> findSpecsCountedAgainstGrant(
      @Param("grantId") UUID grantId,
      @Param("deleted") VmStatus deleted,
      @Param("error") VmStatus error);

  /** Marks a VM as failed if the orchestrator never picked up its create request. */
  @Modifying
  @Query(
      value =
          "UPDATE vms SET status = 'ERROR', updated_at = now() WHERE id = :vmId"
              + " AND status = 'PENDING' AND "
              + WITHOUT_CREATE_JOB,
      nativeQuery = true)
  int markCreateDispatchFailed(@Param("vmId") UUID vmId);

  /** VMs that wait for a creation that nobody works on, because its request got lost. */
  @Query(
      value =
          "SELECT id FROM vms WHERE status = 'PENDING' AND created_at < :before AND "
              + WITHOUT_CREATE_JOB,
      nativeQuery = true)
  List<UUID> findWithLostCreation(@Param("before") Instant before);

  @Modifying
  @Query("UPDATE VmEntity v SET v.status = :next WHERE v.id = :vmId AND v.status = :expected")
  int updateStatusIf(
      @Param("vmId") UUID vmId, @Param("expected") VmStatus expected, @Param("next") VmStatus next);

  @Query(
      "SELECT COUNT(v) FROM VmEntity v WHERE v.tenantDatacenterGrantId IN "
          + "(SELECT g.id FROM TenantDatacenterGrantEntity g WHERE g.tenant.id = :tenantId)")
  long countByTenantId(@Param("tenantId") UUID tenantId);

  /** Numbers that no new VM of the hypervisor may get, because backups with them exist. */
  @Query(
      value = "SELECT vm_number FROM held_vm_numbers WHERE provider_id = :providerId",
      nativeQuery = true)
  Set<Integer> findHeldNumbers(@Param("providerId") UUID providerId);

  /**
   * Notes that the hypervisor put a VM back to an older state, so that what it knows about the VM's
   * guarantee is set again. Does nothing for a VM that never had one.
   */
  @Modifying
  @Query(
      value =
          "UPDATE vms SET applied_tuning = 'unknown'"
              + " WHERE id = :vmId AND applied_tuning IS NOT NULL",
      nativeQuery = true)
  void forgetTuning(@Param("vmId") UUID vmId);
}
