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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.services.blueprint.BlueprintRenderer.RenderedVm;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class BlueprintRendererTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static List<RenderedVm> render(String yaml, Map<String, Object> given) {
    BlueprintDefinition blueprint = BlueprintParser.parse(yaml);
    Map<String, JsonNode> values = new LinkedHashMap<>();
    given.forEach((name, value) -> values.put(name, JSON.valueToTree(value)));
    return BlueprintRenderer.render(
        blueprint, BlueprintInputs.resolve(blueprint.inputs(), values), "shop");
  }

  private static String vms(String fields) {
    return """
    formatVersion: 1
    inputs:
      servers: {type: integer, default: 2, maximum: 4}
      env: {type: string, default: dev, options: [dev, prod]}
    resources:
      web:
        type: vm
        disks: [{sizeGb: 1}]
    """
        + fields.indent(4);
  }

  private static List<String> names(List<RenderedVm> vms) {
    return vms.stream().map(RenderedVm::name).toList();
  }

  @Test
  void namesVmsAfterTheStackAndResource() {
    assertEquals(List.of("shop-web"), names(render(vms(""), Map.of())));
    assertEquals(
        List.of("shop-web-1", "shop-web-2"),
        names(render(vms("count: ${input.servers}"), Map.of())));
  }

  @Test
  void usesTheGivenName() {
    assertEquals(
        List.of("shop-prod"),
        names(render(vms("name: ${stack.name}-${input.env}"), Map.of("env", "prod"))));
    assertEquals(
        List.of("node-1", "node-2", "node-3"),
        names(render(vms("name: node\ncount: ${input.servers}"), Map.of("servers", 3))));
    assertEquals(
        List.of("n0a", "n1a"), names(render(vms("name: n${count.index}a\ncount: 2"), Map.of())));
  }

  @Test
  void aCountOfZeroLeavesTheResourceOut() {
    assertTrue(render(vms("count: ${input.servers}"), Map.of("servers", 0)).isEmpty());
  }

  @Test
  void keepsTheTypeOfAValueThatIsOneExpression() {
    assertEquals(
        4,
        render(vms("cpus: ${ input.servers }"), Map.of("servers", 4)).get(0).properties().cpus());
  }

  @Test
  void leavesShellVariablesAlone() {
    var vm =
        render(vms("customization: {linux: {runcmd: ['echo ${HOME} $1 ${input.env}']}}"), Map.of())
            .get(0);
    assertEquals(
        List.of("echo ${HOME} $1 dev"), vm.properties().customization().getLinux().getRuncmd());
  }

  @Test
  void doesNotReplaceExpressionsInsideAnInputValue() {
    String yaml =
        vms("description: hello ${input.who}").replace("  env:", "  who: {type: string}\n  env:");
    assertEquals(
        "hello ${input.env}",
        render(yaml, Map.of("who", "${input.env}")).get(0).properties().description());
  }

  @Test
  void rejectsTwoVmsWithOneName() {
    String yaml =
        """
        formatVersion: 1
        resources:
          a: {type: vm, name: same, disks: [{sizeGb: 1}]}
          b: {type: vm, name: same, disks: [{sizeGb: 1}]}
        """;
    assertTrue(
        assertThrows(IllegalArgumentException.class, () -> BlueprintParser.parse(yaml))
            .getMessage()
            .contains("more than one VM would be named same"));
  }

  @Test
  void checksInputValues() {
    assertInputError(Map.of("servers", 5), "inputs.servers must be at most 4");
    assertInputError(Map.of("servers", "3"), "inputs.servers must be a whole number");
    assertInputError(Map.of("env", "test"), "inputs.env must be one of dev, prod");
    assertInputError(Map.of("other", 1), "no input named other");
  }

  private static void assertInputError(Map<String, Object> given, String message) {
    String error =
        assertThrows(IllegalArgumentException.class, () -> render(vms(""), given)).getMessage();
    assertTrue(error.contains(message), error);
  }

  @Test
  void needsAValueWithoutADefaultAndDoesNotRepeatSecrets() {
    String yaml =
        """
        formatVersion: 1
        inputs: {pw: {type: string, secret: true}}
        resources: {web: {type: vm, disks: [{sizeGb: 1}]}}
        """;
    for (Map<String, Object> given : List.<Map<String, Object>>of(Map.of(), Map.of("pw", ""))) {
      assertEquals(
          "inputs.pw is required",
          assertThrows(IllegalArgumentException.class, () -> render(yaml, given)).getMessage());
    }
    assertFalse(
        assertThrows(IllegalArgumentException.class, () -> render(yaml, Map.of("pw", 123456)))
            .getMessage()
            .contains("123456"));
  }
}
