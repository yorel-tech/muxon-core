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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.BlueprintInput;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class BlueprintFormatTest {

  private static String yaml(String inputs, String template) {
    return "{formatVersion: 1, inputs: {"
        + inputs
        + "}, resources: {a: {type: vm, template: "
        + template
        + "}, b: {type: vm, disks: [{sizeGb: 1}]}}}";
  }

  @Test
  void describesTheInputsWithTheirChecks() {
    BlueprintInput input =
        BlueprintFormat.inputs(
                yaml(
                    "x: {type: string, minLength: 2, maxLength: 8, pattern: '[a-z]+', default: ab}",
                    "ubuntu"))
            .get(0);

    assertEquals(2, input.getMinLength());
    assertEquals(8, input.getMaxLength());
    assertEquals("[a-z]+", input.getPattern());
    assertEquals("ab", input.getDefault());
  }

  @Test
  void findsTheTemplatesThatTheAuthorChose() {
    assertEquals(Set.of("ubuntu"), BlueprintFormat.templates(yaml("", "ubuntu")));
    assertEquals(
        Set.of("debian", "ubuntu"),
        BlueprintFormat.templates(
            yaml("os: {type: template, options: [debian, ubuntu]}", "'${input.os}'")));
    assertEquals(
        Set.of("debian"),
        BlueprintFormat.templates(yaml("os: {type: template, default: debian}", "'${input.os}'")));
    // The user picks from the tenant's own libraries.
    assertEquals(
        Set.of(), BlueprintFormat.templates(yaml("os: {type: template}", "'${input.os}'")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"'ubuntu-${input.os}'", "'${input.os}'", "'${input.os}${input.os}'"})
  void refusesATemplateThatIsPutTogether(String template) {
    String error =
        assertThrows(
                IllegalArgumentException.class,
                () -> BlueprintFormat.templates(yaml("os: {type: string}", template)))
            .getMessage();
    assertTrue(error.startsWith("resources.a.template must be"), error);
  }

  private static void check(String input, Object value) {
    BlueprintInputs.resolve(
        BlueprintParser.parse(yaml("x: " + input, "ubuntu")).inputs(),
        Map.of("x", (JsonNode) new ObjectMapper().valueToTree(value)));
  }

  @Test
  void checksTextAndNamesTheInputButNotTheValue() {
    String input = "{type: string, minLength: 2, maxLength: 4, pattern: '[a-z]+'}";
    check(input, "abcd");
    for (String wrong : List.of("q", "qwert", "qw1", "1qw")) {
      String error =
          assertThrows(IllegalArgumentException.class, () -> check(input, wrong)).getMessage();
      assertTrue(error.contains("inputs.x must"), error);
      assertTrue(!error.contains(wrong + " ") && !error.endsWith(wrong), error);
    }
    // Characters, not UTF-16 units.
    check("{type: string, maxLength: 1}", "\uD83D\uDE00");
  }

  @Test
  void aPatternCannotHoldUpTheService() {
    String slowInJava = "a".repeat(5000) + "!";
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> check("{type: string, pattern: '(a+)+'}", slowInJava)));
  }
}
