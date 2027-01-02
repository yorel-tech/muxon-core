/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.services.plugin;

import com.yorel.muxon.plugins.PluginManifest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** What plugins can do in this edition. It follows from what the edition contains. */
@Component
public class PluginSupport {

  private final Set<String> types = new HashSet<>();
  private final Set<String> kinds;

  public PluginSupport(List<PluginHostModule> modules, List<PluginCheckKinds> kinds) {
    types.addAll(
        Set.of("runtime", "service", "resource-provider", PluginManifest.UI, PluginManifest.API));
    modules.stream()
        .map(PluginHostModule::capability)
        .filter(type -> type != null)
        .forEach(types::add);
    this.kinds =
        kinds.stream().flatMap(k -> k.kinds().stream()).collect(Collectors.toUnmodifiableSet());
    if (!this.kinds.isEmpty()) {
      types.add(PluginManifest.CHECK);
    }
  }

  public boolean hasType(String type) {
    return types.contains(type);
  }

  /** What of the accepted capabilities is not possible here. */
  List<String> missing(PluginManifest manifest, Set<String> accepted) {
    List<String> missing =
        new ArrayList<>(accepted.stream().filter(type -> !hasType(type)).sorted().toList());
    if (accepted.contains(PluginManifest.CHECK) && hasType(PluginManifest.CHECK)) {
      manifest.checkedKinds().stream()
          .filter(kind -> !kinds.contains(kind))
          .sorted()
          .map(kind -> PluginManifest.CHECK + " of " + kind)
          .forEach(missing::add);
    }
    return missing;
  }
}
