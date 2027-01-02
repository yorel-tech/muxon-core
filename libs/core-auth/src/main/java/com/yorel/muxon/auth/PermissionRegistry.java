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
package com.yorel.muxon.auth;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Every permission action known to this deployment: core actions, enterprise actions and actions
 * declared by activated plugins.
 *
 * <p>An action string is unique across contributors. A second contributor may declare an action
 * that already exists only with the same scope; a conflicting scope is rejected. Actions of a
 * source can be marked unavailable (for example while a plugin is disabled): they stay known, so
 * roles that reference them remain valid, but {@link #isAvailable(String)} returns {@code false}
 * and authorization checks against them must deny.
 */
@Component
public class PermissionRegistry {

  private record Entry(PermissionDefinition definition, Set<String> sources) {}

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final Map<String, Set<String>> workloadRoles = new ConcurrentHashMap<>();
  private final Set<String> unavailableSources = ConcurrentHashMap.newKeySet();

  /** Creates an empty registry. */
  public PermissionRegistry() {}

  /** Creates a registry and registers every contributor, failing on any conflict. */
  @Autowired
  public PermissionRegistry(List<PermissionContributor> contributors) {
    contributors.forEach(c -> register(c.source(), c.permissions()));
  }

  /** Creates a registry holding only the core actions (for code that runs without Spring). */
  public static PermissionRegistry coreOnly() {
    return new PermissionRegistry(List.of(new CorePermissionContributor()));
  }

  /**
   * Registers the actions of {@code source}. Validation happens before any action is stored, so a
   * rejected contribution leaves the registry unchanged.
   *
   * @throws IllegalStateException if an action already exists with a different scope, or is
   *     declared twice with different scopes in this contribution
   */
  public synchronized void register(String source, Collection<PermissionDefinition> definitions) {
    add(source, definitions);
    unavailableSources.remove(source);
  }

  private void add(String source, Collection<PermissionDefinition> definitions) {
    Map<String, PermissionDefinition> incoming = new java.util.LinkedHashMap<>();
    for (PermissionDefinition d : definitions) {
      PermissionDefinition previous = incoming.putIfAbsent(d.action(), d);
      if (previous != null && previous.scope() != d.scope()) {
        throw conflict(source, d, previous.scope(), source);
      }
      Entry existing = entries.get(d.action());
      if (existing != null && existing.definition().scope() != d.scope()) {
        throw conflict(
            source, d, existing.definition().scope(), String.join(", ", existing.sources()));
      }
    }
    for (PermissionDefinition d : incoming.values()) {
      entries
          .computeIfAbsent(d.action(), a -> new Entry(d, ConcurrentHashMap.newKeySet()))
          .sources()
          .add(source);
    }
  }

  /**
   * Replaces what {@code source} registered before. No action that it keeps is missing in between.
   *
   * @param workloadRoles the built-in workload roles that get an action, by action
   * @param available false to keep the actions known without effect
   */
  public synchronized void replace(
      String source,
      Collection<PermissionDefinition> definitions,
      Map<String, Set<String>> workloadRoles,
      boolean available) {
    if (!available) {
      unavailableSources.add(source);
    }
    Map<String, PermissionDefinition> next = new java.util.HashMap<>();
    definitions.forEach(d -> next.put(d.action(), d));
    Map.copyOf(entries)
        .forEach(
            (action, entry) -> {
              PermissionDefinition wanted = next.get(action);
              if (!entry.sources().contains(source) || entry.definition().equals(wanted)) {
                return;
              }
              if (entry.sources().size() > 1) {
                if (wanted == null) {
                  entry.sources().remove(source);
                }
              } else if (wanted == null) {
                entries.remove(action);
                this.workloadRoles.remove(action);
              } else {
                entries.put(action, new Entry(wanted, entry.sources()));
              }
            });
    add(source, definitions);
    if (available) {
      unavailableSources.remove(source);
    }
    next.keySet()
        .forEach(
            action -> this.workloadRoles.put(action, workloadRoles.getOrDefault(action, Set.of())));
  }

  /** The sources that registered the action. */
  public Set<String> sourcesOf(String action) {
    Entry entry = entries.get(action);
    return entry == null ? Set.of() : Set.copyOf(entry.sources());
  }

  /** Every source with at least one action. */
  public Set<String> sources() {
    return entries.values().stream()
        .flatMap(e -> e.sources().stream())
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  /** Available actions that a contributor gave to a built-in workload role. */
  public Set<String> actionsGivenTo(String workloadRole) {
    return workloadRoles.entrySet().stream()
        .filter(e -> e.getValue().contains(workloadRole) && isAvailable(e.getKey()))
        .map(Map.Entry::getKey)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private static IllegalStateException conflict(
      String source, PermissionDefinition d, Permission.Scope existingScope, String owners) {
    return new IllegalStateException(
        "Permission action '"
            + d.action()
            + "' from "
            + source
            + " has scope "
            + d.scope()
            + " but is already defined with scope "
            + existingScope
            + " by "
            + owners);
  }

  /** Marks every action of {@code source} unavailable, keeping it known. */
  public void markUnavailable(String source) {
    unavailableSources.add(source);
  }

  /** Marks the actions of {@code source} available again. */
  public void markAvailable(String source) {
    unavailableSources.remove(source);
  }

  /** True if the action is known, whether or not it is currently available. */
  public boolean isKnown(String action) {
    return entries.containsKey(action);
  }

  /** True if the action is known and at least one contributing source is available. */
  public boolean isAvailable(String action) {
    Entry e = entries.get(action);
    return e != null && e.sources().stream().anyMatch(s -> !unavailableSources.contains(s));
  }

  public Optional<PermissionDefinition> find(String action) {
    return Optional.ofNullable(entries.get(action)).map(Entry::definition);
  }

  public Optional<Permission.Scope> scopeOf(String action) {
    return find(action).map(PermissionDefinition::scope);
  }

  /** All known actions, available or not. */
  public Collection<PermissionDefinition> all() {
    return entries.values().stream().map(Entry::definition).toList();
  }

  /** All available action strings. */
  public Set<String> availableActions() {
    return Collections.unmodifiableSet(
        entries.keySet().stream()
            .filter(this::isAvailable)
            .collect(java.util.stream.Collectors.toSet()));
  }
}
