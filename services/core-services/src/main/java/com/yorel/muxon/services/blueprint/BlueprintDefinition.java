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
package com.yorel.muxon.services.blueprint;

import com.google.re2j.Pattern;
import com.yorel.muxon.db.placement.GroupRule;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * A parsed blueprint.
 *
 * @param inputs by name, in the order they are declared
 * @param resources properties of each VM resource by name, with expressions not replaced yet
 * @param placementGroups by name. Each deployment gets its own.
 */
record BlueprintDefinition(
    Map<String, Input> inputs,
    Map<String, JsonNode> resources,
    Map<String, PlacementGroup> placementGroups) {

  /**
   * @param required whether a VM that would break the rule is refused
   */
  record PlacementGroup(GroupRule.Kind rule, boolean required) {}

  /**
   * Whether it has something that only the enterprise edition can do. Which devices those are is
   * only known in the datacenter that it is deployed to.
   */
  boolean needsEnterprise() {
    return resources.values().stream().anyMatch(vm -> vm.hasNonNull("cpuType"));
  }

  enum InputType {
    STRING,
    INTEGER,
    BOOLEAN,
    /** ID or name of a subnet. */
    SUBNET,
    /** ID or name of a VM template. */
    TEMPLATE,
    /** ID or name of a compute profile. */
    PROFILE;

    String yamlName() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * @param defaultValue null when a value is required
   * @param options the only values allowed; empty when not limited
   * @param pattern what a whole text must match, or null
   */
  record Input(
      String name,
      InputType type,
      String title,
      String description,
      JsonNode defaultValue,
      List<JsonNode> options,
      Integer minimum,
      Integer maximum,
      Integer minLength,
      Integer maxLength,
      Pattern pattern,
      boolean secret) {}
}
