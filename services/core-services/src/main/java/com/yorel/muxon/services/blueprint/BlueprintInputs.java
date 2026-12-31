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

import com.yorel.muxon.services.blueprint.BlueprintDefinition.Input;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/** Checks the values given for a blueprint's inputs and fills in the defaults. */
final class BlueprintInputs {

  private BlueprintInputs() {}

  /** The value of every input. */
  static Map<String, JsonNode> resolve(Map<String, Input> inputs, Map<String, JsonNode> given) {
    return resolve(inputs, given, null);
  }

  /**
   * The same, but every secret input gets the placeholder, whatever was given. The placeholder is
   * not checked, because no fixed text can follow the length and pattern of every input.
   */
  static Map<String, JsonNode> resolve(
      Map<String, Input> inputs, Map<String, JsonNode> given, JsonNode secretPlaceholder) {
    for (String name : given.keySet()) {
      if (!inputs.containsKey(name)) {
        throw new IllegalArgumentException("The blueprint has no input named " + name);
      }
    }
    Map<String, JsonNode> values = new LinkedHashMap<>();
    inputs.forEach(
        (name, input) -> {
          if (input.secret() && secretPlaceholder != null) {
            values.put(name, secretPlaceholder);
            return;
          }
          JsonNode value = given.get(name);
          if (isMissing(value)) {
            value = input.defaultValue();
          } else {
            check(input, value, "inputs." + name);
          }
          if (value == null) {
            throw new IllegalArgumentException("inputs." + name + " is required");
          }
          values.put(name, value);
        });
    return values;
  }

  /** Does not repeat the value in the message, because it can be a password. */
  static void check(Input input, JsonNode value, String path) {
    boolean rightType =
        switch (input.type()) {
          case INTEGER -> value.isInt();
          case BOOLEAN -> value.isBoolean();
          case STRING, SUBNET, TEMPLATE, PROFILE -> value.isString();
        };
    if (!rightType) {
      throw new IllegalArgumentException(
          path
              + switch (input.type()) {
                case INTEGER -> " must be a whole number";
                case BOOLEAN -> " must be true or false";
                case STRING -> " must be text; put it in quotes";
                case SUBNET, TEMPLATE, PROFILE ->
                    " must be the name or ID of a " + input.type().yamlName();
              });
    }
    if (input.minimum() != null && value.intValue() < input.minimum()) {
      throw new IllegalArgumentException(path + " must be at least " + input.minimum());
    }
    if (input.maximum() != null && value.intValue() > input.maximum()) {
      throw new IllegalArgumentException(path + " must be at most " + input.maximum());
    }
    if (input.type() == BlueprintDefinition.InputType.STRING) {
      checkText(input, value.stringValue(), path);
    }
    if (!input.options().isEmpty() && !input.options().contains(value)) {
      throw new IllegalArgumentException(
          path
              + " must be one of "
              + input.options().stream().map(JsonNode::asString).collect(Collectors.joining(", ")));
    }
  }

  private static void checkText(Input input, String text, String path) {
    int length = text.codePointCount(0, text.length());
    if (input.minLength() != null && length < input.minLength()) {
      throw new IllegalArgumentException(
          path + " must have at least " + input.minLength() + " characters");
    }
    if (input.maxLength() != null && length > input.maxLength()) {
      throw new IllegalArgumentException(
          path + " must have at most " + input.maxLength() + " characters");
    }
    if (input.pattern() != null && !input.pattern().matcher(text).matches()) {
      throw new IllegalArgumentException(
          path + " must match the pattern " + input.pattern().pattern());
    }
  }

  private static boolean isMissing(JsonNode value) {
    return value == null || value.isNull() || (value.isString() && value.stringValue().isEmpty());
  }
}
