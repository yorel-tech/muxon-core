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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Replaces the expressions of a blueprint and lists the VMs to create.
 *
 * <p>The expressions are {@code ${input.<name>}}, {@code ${stack.name}} and {@code ${count.index}},
 * which counts the copies of a resource from 0. Other text in braces, such as a shell variable in a
 * first-boot command, stays as it is.
 */
final class BlueprintRenderer {

  static final int MAX_VMS = 50;

  private static final Pattern EXPRESSION =
      Pattern.compile("\\$\\{\\s*((?:inputs?|stack|count)\\.[^}\\s]*)\\s*}");
  private static final Pattern VM_NAME =
      Pattern.compile("[a-zA-Z0-9]([-a-zA-Z0-9]{0,61}[a-zA-Z0-9])?");

  private static final JsonMapper STRICT =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
          .build();

  private BlueprintRenderer() {}

  /**
   * @param resource name of the resource in the blueprint
   * @param name name of the VM
   */
  record RenderedVm(String resource, String name, BlueprintVmProperties properties) {}

  /** Lists the VMs in the order of the blueprint. {@code inputs} has a value for every input. */
  static List<RenderedVm> render(
      BlueprintDefinition definition, Map<String, JsonNode> inputs, String stackName) {
    List<RenderedVm> vms = new ArrayList<>();
    Set<String> names = new HashSet<>();
    definition
        .resources()
        .forEach(
            (resource, node) -> {
              String path = "resources." + resource;
              int count = count(node.get("count"), inputs, stackName, path + ".count");
              if (vms.size() + count > MAX_VMS) {
                throw new IllegalArgumentException(
                    "A blueprint can create at most " + MAX_VMS + " VMs");
              }
              for (int i = 0; i < count; i++) {
                JsonNode replaced = replace(node, new Scope(inputs, stackName, i), path);
                BlueprintVmProperties properties = convert(replaced, path);
                String name =
                    properties.name() != null ? properties.name() : stackName + "-" + resource;
                if (count > 1 && !usesIndex(node.path("name"))) {
                  name += "-" + (i + 1);
                }
                if (!VM_NAME.matcher(name).matches()) {
                  throw new IllegalArgumentException(
                      path
                          + ".name: a VM name can have up to 63 letters, digits and hyphens, not "
                          + name);
                }
                if (!names.add(name)) {
                  throw new IllegalArgumentException(
                      path + ".name: more than one VM would be named " + name);
                }
                vms.add(new RenderedVm(resource, name, properties));
              }
            });
    return vms;
  }

  /** Name of the input if the text is one input expression and nothing else, or null. */
  static String soleInput(String text) {
    Matcher matcher = EXPRESSION.matcher(text);
    return matcher.matches() && matcher.group(1).startsWith("input.")
        ? matcher.group(1).substring("input.".length())
        : null;
  }

  static boolean hasExpression(String text) {
    return EXPRESSION.matcher(text).find();
  }

  static Set<String> inputsIn(String text) {
    return EXPRESSION
        .matcher(text)
        .results()
        .map(match -> match.group(1))
        .filter(expression -> expression.startsWith("input."))
        .map(expression -> expression.substring("input.".length()))
        .collect(Collectors.toSet());
  }

  /** What the expressions stand for. {@code index} is null outside the copies of a resource. */
  private record Scope(Map<String, JsonNode> inputs, String stackName, Integer index) {

    JsonNode value(String expression, String path) {
      if (expression.equals("stack.name")) {
        return JsonNodeFactory.instance.stringNode(stackName);
      }
      if (expression.equals("count.index") && index != null) {
        return JsonNodeFactory.instance.numberNode(index);
      }
      JsonNode value =
          expression.startsWith("input.")
              ? inputs.get(expression.substring("input.".length()))
              : null;
      if (value == null) {
        throw new IllegalArgumentException(
            path
                + ": ${"
                + expression
                + "} is not known here. Use ${input.<name>} with an input the blueprint declares,"
                + " ${stack.name} or ${count.index}.");
      }
      return value;
    }
  }

  private static int count(
      JsonNode node, Map<String, JsonNode> inputs, String stackName, String path) {
    if (node == null || node.isNull()) {
      return 1;
    }
    JsonNode count = replace(node, new Scope(inputs, stackName, null), path);
    if (!count.isInt() || count.intValue() < 0) {
      throw new IllegalArgumentException(path + " must be a whole number, 0 or more");
    }
    return count.intValue();
  }

  private static boolean usesIndex(JsonNode name) {
    return EXPRESSION
        .matcher(name.asString(""))
        .results()
        .anyMatch(match -> match.group(1).equals("count.index"));
  }

  private static JsonNode replace(JsonNode node, Scope scope, String path) {
    if (node.isObject()) {
      ObjectNode out = JsonNodeFactory.instance.objectNode();
      node.properties()
          .forEach(
              entry ->
                  out.set(
                      entry.getKey(),
                      replace(entry.getValue(), scope, path + "." + entry.getKey())));
      return out;
    }
    if (node.isArray()) {
      ArrayNode out = JsonNodeFactory.instance.arrayNode();
      for (int i = 0; i < node.size(); i++) {
        out.add(replace(node.get(i), scope, path + "[" + i + "]"));
      }
      return out;
    }
    return node.isString() ? replaceText(node, scope, path) : node;
  }

  private static JsonNode replaceText(JsonNode node, Scope scope, String path) {
    Matcher matcher = EXPRESSION.matcher(node.stringValue());
    if (matcher.matches()) {
      // The whole value is one expression, so it keeps its type, such as a number.
      return scope.value(matcher.group(1), path);
    }
    return JsonNodeFactory.instance.stringNode(
        matcher
            .reset()
            .replaceAll(
                match -> Matcher.quoteReplacement(scope.value(match.group(1), path).asString())));
  }

  private static BlueprintVmProperties convert(JsonNode node, String path) {
    try {
      return STRICT.treeToValue(node, BlueprintVmProperties.class);
    } catch (JacksonException e) {
      // The parser's own message can repeat the value, which can be a password.
      StringBuilder where = new StringBuilder(path);
      for (JacksonException.Reference reference : e.getPath()) {
        if (reference.getPropertyName() != null) {
          where.append('.').append(reference.getPropertyName());
        } else {
          where.append('[').append(reference.getIndex()).append(']');
        }
      }
      throw new IllegalArgumentException(
          where
              + (e instanceof UnrecognizedPropertyException
                  ? " is not a known field"
                  : " has a value that is not allowed there"));
    }
  }
}
