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

import com.google.re2j.PatternSyntaxException;
import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.Input;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.InputType;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.PlacementGroup;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Reads and checks the YAML of a blueprint. Every problem is reported as an {@link
 * IllegalArgumentException} that names the place in the file.
 */
final class BlueprintParser {

  private static final YAMLMapper YAML =
      YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

  private static final Pattern INPUT_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,62}");
  private static final Pattern RESOURCE_NAME =
      Pattern.compile("[a-zA-Z0-9]([-a-zA-Z0-9]{0,61}[a-zA-Z0-9])?");
  private static final Pattern PASSWORD_PATH =
      Pattern.compile(
          "customization\\.(linux\\.users\\[\\d+]\\.password"
              + "|windows\\.adminPassword|windows\\.joinDomain\\.password)");

  private static final int MAX_PATTERN = 200;

  private BlueprintParser() {}

  static BlueprintDefinition parse(String yaml) {
    JsonNode root = read(yaml);
    requireObject(root, "The blueprint");
    requireKnownFields(root, Set.of("formatVersion", "inputs", "placementGroups", "resources"), "");
    JsonNode version = root.get("formatVersion");
    if (version == null || !version.isInt() || version.intValue() != 1) {
      throw new IllegalArgumentException("formatVersion must be 1");
    }

    Map<String, Input> inputs = new LinkedHashMap<>();
    if (root.hasNonNull("inputs")) {
      requireObject(root.get("inputs"), "inputs");
      root.get("inputs")
          .properties()
          .forEach(entry -> inputs.put(entry.getKey(), input(entry.getKey(), entry.getValue())));
    }

    Map<String, PlacementGroup> groups = new LinkedHashMap<>();
    if (root.hasNonNull("placementGroups")) {
      requireObject(root.get("placementGroups"), "placementGroups");
      root.get("placementGroups")
          .properties()
          .forEach(entry -> groups.put(entry.getKey(), group(entry.getKey(), entry.getValue())));
    }

    Map<String, JsonNode> resources = new LinkedHashMap<>();
    JsonNode resourcesNode = root.get("resources");
    if (resourcesNode == null || !resourcesNode.isObject() || resourcesNode.isEmpty()) {
      throw new IllegalArgumentException("resources must have at least one VM");
    }
    for (Map.Entry<String, JsonNode> entry : resourcesNode.properties()) {
      String path = "resources." + entry.getKey();
      if (!RESOURCE_NAME.matcher(entry.getKey()).matches()) {
        throw new IllegalArgumentException(
            path + ": a resource name can have up to 63 letters, digits and hyphens");
      }
      requireObject(entry.getValue(), path);
      if (!"vm".equals(entry.getValue().path("type").asString(""))) {
        throw new IllegalArgumentException(path + ".type must be vm");
      }
      requireSecretsInPasswordsOnly(entry.getValue(), "", path, inputs);
      JsonNode group = entry.getValue().path("placementGroup");
      if (group.isString() && !BlueprintRenderer.hasExpression(group.stringValue())) {
        requireDeclaredGroup(group.stringValue(), groups, path);
      }
      resources.put(entry.getKey(), entry.getValue());
    }

    BlueprintDefinition definition = new BlueprintDefinition(inputs, resources, groups);
    // Replacing every input with a sample shows misspelled fields and wrong types on save, and not
    // only when someone deploys the blueprint.
    BlueprintRenderer.render(definition, samples(inputs), "stack");
    return definition;
  }

  private static JsonNode read(String yaml) {
    try {
      return YAML.readTree(yaml);
    } catch (JacksonException e) {
      int line = e.getLocation() == null ? -1 : e.getLocation().getLineNr();
      throw new IllegalArgumentException(
          "The blueprint is not valid YAML"
              + (line > 0 ? " (line " + line + ")" : "")
              + ": "
              + e.getOriginalMessage().lines().findFirst().orElse(""));
    }
  }

  /** A value from an input is only known, and checked, when the blueprint is deployed. */
  static void requireDeclaredGroup(
      String group, Map<String, PlacementGroup> groups, String resourcePath) {
    if (!groups.containsKey(group)) {
      throw new IllegalArgumentException(
          resourcePath
              + ".placementGroup: "
              + group
              + " is not one of the placementGroups of the blueprint");
    }
  }

  private static PlacementGroup group(String name, JsonNode node) {
    String path = "placementGroups." + name;
    if (!RESOURCE_NAME.matcher(name).matches()) {
      throw new IllegalArgumentException(
          path + ": a group name can have up to 63 letters, digits and hyphens");
    }
    requireObject(node, path);
    requireKnownFields(node, Set.of("rule", "required"), path + ".");
    String rule = text(node, "rule", path);
    boolean apart = "apart".equals(rule);
    if (!apart && !"together".equals(rule)) {
      throw new IllegalArgumentException(path + ".rule must be apart or together");
    }
    return new PlacementGroup(
        apart ? GroupRule.Kind.APART : GroupRule.Kind.TOGETHER, bool(node, "required", path));
  }

  private static Input input(String name, JsonNode node) {
    String path = "inputs." + name;
    if (!INPUT_NAME.matcher(name).matches()) {
      throw new IllegalArgumentException(
          path + ": an input name starts with a letter and has letters, digits, _ and - only");
    }
    requireObject(node, path);
    requireKnownFields(
        node,
        Set.of(
            "type",
            "title",
            "description",
            "default",
            "options",
            "minimum",
            "maximum",
            "minLength",
            "maxLength",
            "pattern",
            "secret"),
        path + ".");

    InputType type = inputType(node.get("type"), path);
    boolean secret = bool(node, "secret", path);
    Integer minimum = integer(node, "minimum", path);
    Integer maximum = integer(node, "maximum", path);
    if ((minimum != null || maximum != null) && type != InputType.INTEGER) {
      throw new IllegalArgumentException(path + ": minimum and maximum need type integer");
    }
    if (minimum != null && maximum != null && minimum > maximum) {
      throw new IllegalArgumentException(path + ".minimum is greater than maximum");
    }
    Integer minLength = integer(node, "minLength", path);
    Integer maxLength = integer(node, "maxLength", path);
    com.google.re2j.Pattern pattern = pattern(node, path);
    if ((minLength != null || maxLength != null || pattern != null) && type != InputType.STRING) {
      throw new IllegalArgumentException(
          path + ": minLength, maxLength and pattern need type string");
    }
    if ((minLength != null && minLength < 0) || (maxLength != null && maxLength < 1)) {
      throw new IllegalArgumentException(
          path + ": minLength must be 0 or more, and maxLength 1 or more");
    }
    if (minLength != null && maxLength != null && minLength > maxLength) {
      throw new IllegalArgumentException(path + ".minLength is greater than maxLength");
    }
    if (secret && type != InputType.STRING) {
      throw new IllegalArgumentException(path + ": secret needs type string");
    }
    if (secret && (node.hasNonNull("default") || node.hasNonNull("options"))) {
      throw new IllegalArgumentException(
          path + ": a secret input cannot have a default or options, which everyone could read");
    }

    List<JsonNode> options = new ArrayList<>();
    if (node.hasNonNull("options")) {
      if (!node.get("options").isArray() || node.get("options").isEmpty()) {
        throw new IllegalArgumentException(path + ".options must be a list of values");
      }
      node.get("options").forEach(options::add);
    }
    JsonNode defaultValue = node.hasNonNull("default") ? node.get("default") : null;
    Input input =
        new Input(
            name,
            type,
            text(node, "title", path),
            text(node, "description", path),
            defaultValue,
            List.copyOf(options),
            minimum,
            maximum,
            minLength,
            maxLength,
            pattern,
            secret);
    options.forEach(option -> BlueprintInputs.check(input, option, path + ".options"));
    if (defaultValue != null) {
      BlueprintInputs.check(input, defaultValue, path + ".default");
    }
    return input;
  }

  private static com.google.re2j.Pattern pattern(JsonNode node, String path) {
    String text = text(node, "pattern", path);
    if (text == null) {
      return null;
    }
    if (text.length() > MAX_PATTERN) {
      throw new IllegalArgumentException(
          path + ".pattern can have at most " + MAX_PATTERN + " characters");
    }
    try {
      return com.google.re2j.Pattern.compile(text);
    } catch (PatternSyntaxException e) {
      throw new IllegalArgumentException(
          path + ".pattern is not a valid RE2 expression: " + e.getDescription());
    }
  }

  private static InputType inputType(JsonNode node, String path) {
    for (InputType type : InputType.values()) {
      if (node != null && node.isString() && type.yamlName().equals(node.stringValue())) {
        return type;
      }
    }
    throw new IllegalArgumentException(
        path + ".type must be string, integer, boolean, subnet, template or profile");
  }

  /**
   * Only password fields are encrypted and left out of API responses. So a secret input may be used
   * nowhere else, and a password must come from a secret input, because everyone who can deploy the
   * blueprint can read it.
   */
  private static void requireSecretsInPasswordsOnly(
      JsonNode node, String field, String resource, Map<String, Input> inputs) {
    if (node.isObject()) {
      node.properties()
          .forEach(
              entry ->
                  requireSecretsInPasswordsOnly(
                      entry.getValue(),
                      field.isEmpty() ? entry.getKey() : field + "." + entry.getKey(),
                      resource,
                      inputs));
    } else if (node.isArray()) {
      for (int i = 0; i < node.size(); i++) {
        requireSecretsInPasswordsOnly(node.get(i), field + "[" + i + "]", resource, inputs);
      }
    } else if (!node.isNull()) {
      String path = resource + "." + field;
      String text = node.asString();
      if (PASSWORD_PATH.matcher(field).matches()) {
        Input input = inputs.get(BlueprintRenderer.soleInput(text));
        if (input == null || !input.secret()) {
          throw new IllegalArgumentException(
              path + " must be ${input.<name>} with an input that has secret: true");
        }
      } else if (BlueprintRenderer.inputsIn(text).stream()
          .map(inputs::get)
          .anyMatch(input -> input != null && input.secret())) {
        throw new IllegalArgumentException(
            path + ": a secret input can be used only for a password in customization");
      }
    }
  }

  private static Map<String, JsonNode> samples(Map<String, Input> inputs) {
    JsonNodeFactory json = JsonNodeFactory.instance;
    Map<String, JsonNode> samples = new LinkedHashMap<>();
    inputs.forEach(
        (name, input) -> {
          JsonNode sample =
              switch (input.type()) {
                case INTEGER ->
                    json.numberNode(
                        input.minimum() != null
                            ? input.minimum()
                            : input.maximum() != null ? Math.min(1, input.maximum()) : 1);
                case BOOLEAN -> json.booleanNode(false);
                case STRING -> json.stringNode("sample");
                case SUBNET, TEMPLATE, PROFILE -> json.stringNode(new UUID(0, 0).toString());
              };
          if (!input.options().isEmpty()) {
            sample = input.options().get(0);
          }
          samples.put(name, input.defaultValue() != null ? input.defaultValue() : sample);
        });
    return samples;
  }

  private static void requireObject(JsonNode node, String path) {
    if (node == null || !node.isObject()) {
      throw new IllegalArgumentException(path + " must have fields (name: value)");
    }
  }

  private static void requireKnownFields(JsonNode node, Set<String> known, String prefix) {
    for (Map.Entry<String, JsonNode> entry : node.properties()) {
      if (!known.contains(entry.getKey())) {
        throw new IllegalArgumentException(prefix + entry.getKey() + " is not a known field");
      }
    }
  }

  private static String text(JsonNode node, String field, String path) {
    if (!node.hasNonNull(field)) {
      return null;
    }
    if (!node.get(field).isString()) {
      throw new IllegalArgumentException(path + "." + field + " must be text");
    }
    return node.get(field).stringValue();
  }

  private static Integer integer(JsonNode node, String field, String path) {
    if (!node.hasNonNull(field)) {
      return null;
    }
    if (!node.get(field).isInt()) {
      throw new IllegalArgumentException(path + "." + field + " must be a whole number");
    }
    return node.get(field).intValue();
  }

  private static boolean bool(JsonNode node, String field, String path) {
    if (!node.hasNonNull(field)) {
      return false;
    }
    if (!node.get(field).isBoolean()) {
      throw new IllegalArgumentException(path + "." + field + " must be true or false");
    }
    return node.get(field).booleanValue();
  }
}
