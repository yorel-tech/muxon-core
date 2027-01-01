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
package com.yorel.muxon.services.capacity;

import com.yorel.muxon.api.model.CapacityAmounts;
import com.yorel.muxon.api.model.DatacenterCapacitySummary;
import com.yorel.muxon.common.EntityNotFoundException;
import com.yorel.muxon.db.placement.Capacity;
import com.yorel.muxon.db.placement.CapacityRules;
import com.yorel.muxon.db.placement.ClusterState;
import com.yorel.muxon.db.placement.GrantShare;
import com.yorel.muxon.db.placement.Guarantee;
import com.yorel.muxon.db.placement.PlacementStore;
import com.yorel.muxon.db.repository.DatacenterRepository;
import com.yorel.muxon.web.exceptions.CapacityException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** What a datacenter has given out and promised, and whether another promise can be kept. */
@Service
public class DatacenterCapacityService {

  private final PlacementStore store;
  private final DatacenterRepository datacenters;
  private final ObjectProvider<GuaranteeEdition> edition;
  private final TransactionTemplate transaction;

  @PersistenceContext private EntityManager entityManager;

  public DatacenterCapacityService(
      PlacementStore store,
      DatacenterRepository datacenters,
      ObjectProvider<GuaranteeEdition> edition,
      PlatformTransactionManager transactionManager) {
    this.store = store;
    this.datacenters = datacenters;
    this.edition = edition;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * Changes the limits of a tenant or what a datacenter may give out, unless the servers could then
   * not keep what is guaranteed. Changes of one datacenter take turns. To change a grant, lock it
   * first in the same transaction.
   *
   * @throws CapacityException if more would be guaranteed than there is. What was too much before
   *     may stay, and may become less.
   */
  public <T> T change(UUID datacenterId, Supplier<T> change) {
    return transaction.execute(
        status -> {
          store.lockCapacity(datacenterId);
          Capacity before = new Capacity(store.capacityOf(datacenterId));
          T result = change.get();
          if (entityManager != null) {
            entityManager.flush();
          }
          ClusterState state = store.capacityOf(datacenterId);
          requireSound(datacenterId, state.rules());
          requireCovered(before, new Capacity(state));
          return result;
        });
  }

  private void requireSound(UUID datacenterId, CapacityRules rules) {
    for (GrantShare share : rules.shares()) {
      if (share.cpuPercent() > 0 && share.maxCpus() == null) {
        throw unprocessable("A guaranteed share of the CPUs needs a CPU limit for the tenant");
      }
      if (share.memoryPercent() > 0 && share.maxMemoryMb() == null) {
        throw unprocessable("A guaranteed share of the memory needs a memory limit for the tenant");
      }
    }
    if (!rules.guaranteesMemory()) {
      return;
    }
    if (rules.memoryRatio() == null) {
      throw unprocessable(
          "Memory can only be guaranteed in a datacenter that limits how much memory it gives out."
              + " Set a memory ratio or turn memory overcommit off.");
    }
    if (rules.memoryRatio() > 1 && store.isLibvirt(datacenterId)) {
      throw unprocessable(
          "On libvirt, memory can only be guaranteed in a datacenter without memory overcommit");
    }
  }

  private static void requireCovered(Capacity before, Capacity after) {
    Guarantee had = before.missing();
    Guarantee missing = after.missing();
    List<String> exceeded = new ArrayList<>();
    Guarantee left = before.guaranteeable().minus(before.guaranteed());
    if (missing.cpus() > had.cpus() + 1e-6) {
      exceeded.add(CapacityText.cpus(left.cpus()));
    }
    if (missing.memoryMb() > had.memoryMb()) {
      exceeded.add(CapacityText.memory(left.memoryMb()));
    }
    if (!exceeded.isEmpty()) {
      throw new CapacityException(
          CapacityException.CAPACITY_EXCEEDED,
          "The servers of the datacenter cannot guarantee this much. "
              + String.join(" and ", exceeded)
              + (exceeded.size() == 1 && exceeded.getFirst().startsWith("1 CPU") ? " is" : " are")
              + " left to guarantee.");
    }
  }

  @Transactional(readOnly = true)
  public DatacenterCapacitySummary summary(UUID datacenterId) {
    if (!datacenters.existsById(datacenterId)) {
      throw new EntityNotFoundException("Datacenter not found: " + datacenterId);
    }
    ClusterState state = store.capacityOf(datacenterId);
    CapacityRules rules = state.rules();
    Capacity capacity = new Capacity(state);
    Guarantee guaranteed = capacity.guaranteed();
    Guarantee left = capacity.guaranteeable().minus(guaranteed).or(Guarantee.NONE);
    Guarantee used =
        rules.shares().stream()
            .map(share -> capacity.usedBy(share.grantId()))
            .reduce(Guarantee.NONE, Guarantee::plus);
    boolean guarantees = edition.getIfAvailable() != null;

    CapacityAmounts memory =
        limits(rules.shares(), GrantShare::maxMemoryMb, capacity.usable().memoryMb())
            .installed(capacity.installed().memoryMb())
            .usable(capacity.usable().memoryMb())
            .given(capacity.given().memoryMb())
            .ratio(rules.memoryRatio());
    CapacityAmounts cpu =
        limits(rules.shares(), GrantShare::maxCpus, capacity.usable().cpus())
            .installed(capacity.installed().cpus())
            .usable(capacity.usable().cpus())
            .given(capacity.given().cpus())
            .ratio(rules.cpuRatio());
    if (guarantees) {
      memory
          .guaranteed((double) guaranteed.memoryMb())
          .guaranteedToVms((double) used.memoryMb())
          .guaranteeable((double) left.memoryMb());
      cpu.guaranteed(guaranteed.cpus()).guaranteedToVms(used.cpus()).guaranteeable(left.cpus());
    }
    return new DatacenterCapacitySummary()
        .serverCount(state.nodes().size())
        .spareServers(rules.spareNodes())
        .memory(memory)
        .cpu(cpu);
  }

  private static CapacityAmounts limits(
      List<GrantShare> shares, Function<GrantShare, Long> limit, double usable) {
    long sum = shares.stream().map(limit).filter(Objects::nonNull).mapToLong(Long::longValue).sum();
    return new CapacityAmounts()
        .limits((double) sum)
        .tenantsWithoutLimit((int) shares.stream().map(limit).filter(Objects::isNull).count())
        .limitsExceedHardware(sum > usable);
  }

  private static ResponseStatusException unprocessable(String message) {
    return new ResponseStatusException(HttpStatusCode.valueOf(422), message);
  }
}
