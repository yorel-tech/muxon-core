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
package com.yorel.muxon.services;

import com.yorel.muxon.db.model.DatacenterEntity;
import com.yorel.muxon.db.model.FloatingIpEntity;
import com.yorel.muxon.db.model.NetworkEdgeNodeEntity;
import com.yorel.muxon.db.model.PublicIpPoolEntity;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.db.repository.FloatingIpRepository;
import com.yorel.muxon.db.repository.NetworkEdgeNodeRepository;
import com.yorel.muxon.db.repository.PublicIpPoolRepository;
import com.yorel.muxon.providers.network.EdgeNodeCapabilities;
import com.yorel.muxon.providers.network.Ipv4;
import jakarta.persistence.EntityNotFoundException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PublicIpPoolsService {

  @Autowired private PublicIpPoolRepository poolRepository;

  @Autowired private DatacenterRepository datacenterRepository;

  @Autowired private FloatingIpRepository floatingIpRepository;

  @Autowired private NetworkEdgeNodeRepository edgeNodeRepository;

  public List<PublicIpPoolEntity> listByDatacenter(UUID datacenterId) {
    return poolRepository.findByDatacenterId(datacenterId);
  }

  @Transactional
  public PublicIpPoolEntity create(
      UUID datacenterId, String cidr, String name, String description) {
    DatacenterEntity dc =
        datacenterRepository
            .findById(datacenterId)
            .orElseThrow(
                () -> new EntityNotFoundException("Datacenter not found: " + datacenterId));

    if (poolRepository.existsByDatacenterIdAndCidr(datacenterId, cidr)) {
      throw new IllegalStateException(
          "CONFLICT: Public IP pool with CIDR '" + cidr + "' already exists in this datacenter");
    }

    PublicIpPoolEntity entity = new PublicIpPoolEntity();
    entity.setDatacenter(dc);
    entity.setCidr(cidr);
    entity.setName(name);
    entity.setDescription(description);
    entity.setTotalIps(computeTotalIps(cidr));
    entity.setAllocatedIps(0);
    entity.setStatus("ACTIVE");
    return poolRepository.save(entity);
  }

  public PublicIpPoolEntity getById(UUID poolId) {
    return poolRepository
        .findById(poolId)
        .orElseThrow(() -> new EntityNotFoundException("Public IP pool not found: " + poolId));
  }

  @Transactional
  public void delete(UUID poolId) {
    if (!poolRepository.existsById(poolId)) {
      throw new EntityNotFoundException("Public IP pool not found: " + poolId);
    }
    poolRepository.deleteById(poolId);
  }

  @Transactional
  public PublicIpPoolEntity incrementAllocated(UUID poolId) {
    PublicIpPoolEntity pool = getById(poolId);
    if (pool.getAllocatedIps() >= pool.getTotalIps()) {
      throw new IllegalStateException("POOL_EXHAUSTED: No available IPs in pool " + poolId);
    }
    pool.setAllocatedIps(pool.getAllocatedIps() + 1);
    return poolRepository.save(pool);
  }

  /**
   * Takes a free address from the pool. Network and broadcast addresses are skipped, and so is the
   * upstream router. The pool row stays locked until the transaction ends.
   *
   * @return empty if the pool has no free address
   */
  @Transactional
  public Optional<String> takeAddress(UUID poolId) {
    PublicIpPoolEntity pool = poolRepository.findForUpdate(poolId).orElse(null);
    if (pool == null || !Ipv4.isCidr(pool.getCidr())) {
      return Optional.empty();
    }
    Set<String> taken =
        floatingIpRepository.findByPublicIpPoolId(poolId).stream()
            .map(FloatingIpEntity::getIpAddress)
            .collect(Collectors.toCollection(HashSet::new));
    for (NetworkEdgeNodeEntity node :
        edgeNodeRepository.findByDatacenterId(pool.getDatacenter().getId())) {
      if (node.getCapabilities() != null) {
        taken.add(EdgeNodeCapabilities.parse(node.getCapabilities()).upstreamNextHop());
      }
    }
    long size = Ipv4.size(pool.getCidr());
    long network = Ipv4.network(pool.getCidr());
    long first = size > 2 ? 1 : 0;
    long last = size > 2 ? size - 2 : size - 1;
    for (long offset = first; offset <= last; offset++) {
      String address = Ipv4.toText(network + offset);
      if (!taken.contains(address)) {
        incrementAllocated(poolId);
        return Optional.of(address);
      }
    }
    return Optional.empty();
  }

  @Transactional
  public PublicIpPoolEntity decrementAllocated(UUID poolId) {
    PublicIpPoolEntity pool = getById(poolId);
    if (pool.getAllocatedIps() > 0) {
      pool.setAllocatedIps(pool.getAllocatedIps() - 1);
    }
    return poolRepository.save(pool);
  }

  private int computeTotalIps(String cidr) {
    if (!Ipv4.isCidr(cidr)) {
      return 0;
    }
    long size = Ipv4.size(cidr);
    return (int) Math.min(Integer.MAX_VALUE, size > 2 ? size - 2 : size);
  }
}
