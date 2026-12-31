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

import com.yorel.muxon.api.model.BlueprintInput;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.Input;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.InputType;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** What an edition can learn from the YAML of a blueprint without deploying it. */
public final class BlueprintFormat {

  private BlueprintFormat() {}

  /**
   * The inputs that the definition declares, in their order.
   *
   * @throws IllegalArgumentException if the definition is not valid
   */
  public static List<BlueprintInput> inputs(String definition) {
    return BlueprintParser.parse(definition).inputs().values().stream()
        .map(BlueprintFormat::toApi)
        .toList();
  }

  /**
   * The VM templates that the author chose, by name or ID: those written in a resource, and the
   * options and defaults of template inputs.
   *
   * @throws IllegalArgumentException if the definition is not valid, or puts the name of a template
   *     together in a way that hides which one is meant
   */
  public static Set<String> templates(String definition) {
    BlueprintDefinition blueprint = BlueprintParser.parse(definition);
    Set<String> templates = new LinkedHashSet<>();
    for (Map.Entry<String, JsonNode> resource : blueprint.resources().entrySet()) {
      JsonNode node = resource.getValue().get("template");
      if (node == null || node.isNull()) {
        continue;
      }
      String text = node.asString();
      if (!BlueprintRenderer.hasExpression(text)) {
        templates.add(text);
        continue;
      }
      Input input = blueprint.inputs().get(BlueprintRenderer.soleInput(text));
      if (input == null || input.type() != InputType.TEMPLATE) {
        throw new IllegalArgumentException(
            "resources."
                + resource.getKey()
                + ".template must be the name or ID of a template, or ${input.<name>} with an input"
                + " of type template");
      }
    }
    for (Input input : blueprint.inputs().values()) {
      if (input.type() == InputType.TEMPLATE) {
        input.options().forEach(option -> templates.add(option.stringValue()));
        if (input.defaultValue() != null) {
          templates.add(input.defaultValue().stringValue());
        }
      }
    }
    return templates;
  }

  private static BlueprintInput toApi(Input input) {
    return new BlueprintInput()
        .name(input.name())
        .type(BlueprintInput.TypeEnum.fromValue(input.type().yamlName()))
        .title(input.title())
        .description(input.description())
        .required(input.defaultValue() == null)
        .secret(input.secret())
        ._default(plain(input.defaultValue()))
        .options(input.options().stream().map(BlueprintFormat::plain).toList())
        .minimum(input.minimum())
        .maximum(input.maximum())
        .minLength(input.minLength())
        .maxLength(input.maxLength())
        .pattern(input.pattern() == null ? null : input.pattern().pattern());
  }

  private static Object plain(JsonNode value) {
    if (value == null) {
      return null;
    }
    if (value.isBoolean()) {
      return value.booleanValue();
    }
    return value.isInt() ? value.intValue() : value.asString();
  }
}
