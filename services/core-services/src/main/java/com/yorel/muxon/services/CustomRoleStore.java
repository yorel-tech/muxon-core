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

import com.yorel.muxon.auth.CustomRoleSource;
import com.yorel.muxon.db.cache.CacheChanges;
import com.yorel.muxon.db.model.CustomRoleEntity;
import com.yorel.muxon.db.repository.CustomRoleRepository;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The actions of the custom roles, for permission checks. They are cached for a short time, and the
 * process that changes a role forgets the cache at once.
 */
@Component
public class CustomRoleStore implements CustomRoleSource {

  private static final Duration TTL = Duration.ofSeconds(30);

  private record Snapshot(Map<String, Set<String>> actions, long loadedAt) {}

  private final CustomRoleRepository roles;
  private final CacheChanges cacheChanges;
  private volatile Snapshot snapshot;

  public CustomRoleStore(CustomRoleRepository roles, CacheChanges cacheChanges) {
    this.roles = roles;
    this.cacheChanges = cacheChanges;
    cacheChanges.onChange(CacheChanges.CUSTOM_ROLES, key -> snapshot = null);
  }

  @Override
  public Set<String> actionsOf(String roleName) {
    Snapshot current = snapshot;
    if (current == null || System.nanoTime() - current.loadedAt() > TTL.toNanos()) {
      long loadedAt = System.nanoTime();
      current =
          new Snapshot(
              roles.findAll().stream()
                  .collect(
                      Collectors.toUnmodifiableMap(
                          CustomRoleEntity::getName, role -> Set.copyOf(role.getActions()))),
              loadedAt);
      snapshot = current;
    }
    return current.actions().getOrDefault(roleName, Set.of());
  }

  /** Call within the transaction that changes a role. */
  public void forget() {
    cacheChanges.changedAll(CacheChanges.CUSTOM_ROLES);
  }
}
