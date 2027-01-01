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

import com.yorel.muxon.db.placement.GroupRule;
import com.yorel.muxon.services.blueprint.BlueprintDefinition.InputType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BlueprintParserTest {

  private static final String WEB_AND_DB =
      """
      formatVersion: 1
      inputs:
        web-servers: {type: integer, title: Web servers, default: 2, minimum: 1, maximum: 5}
        size: {type: string, options: [Small, Large]}
        network: {type: subnet}
        password: {type: string, secret: true}
      resources:
        web:
          type: vm
          count: ${input.web-servers}
          template: ubuntu-24.04
          profile: ${input.size}
          networks:
            - subnet: ${input.network}
              securityGroups: [web]
          customization:
            osFamily: linux
            linux:
              users:
                - name: admin
                  password: ${input.password}
              runcmd:
                - echo "${HOME} on ${stack.name}"
        db:
          type: vm
          cpus: 4
          memoryMb: 8192
          storageClass: fast-ssd
          disks: [{sizeGb: 40}, {sizeGb: 200, storageClass: balanced}]
      """;

  /** A valid blueprint around the given fields of its only VM. */
  private static String vm(String fields) {
    return """
    formatVersion: 1
    inputs:
      secret: {type: string, secret: true}
      text: {type: string}
    resources:
      web:
        type: vm
        disks: [{sizeGb: 1}]
    """
        + fields.indent(4);
  }

  private static String error(String yaml) {
    return assertThrows(IllegalArgumentException.class, () -> BlueprintParser.parse(yaml))
        .getMessage();
  }

  @Test
  void readsInputsAndResourcesInOrder() {
    BlueprintDefinition blueprint = BlueprintParser.parse(WEB_AND_DB);

    assertEquals(
        List.of("web-servers", "size", "network", "password"),
        List.copyOf(blueprint.inputs().keySet()));
    assertEquals(List.of("web", "db"), List.copyOf(blueprint.resources().keySet()));
    var servers = blueprint.inputs().get("web-servers");
    assertEquals(InputType.INTEGER, servers.type());
    assertEquals("Web servers", servers.title());
    assertEquals(2, servers.defaultValue().intValue());
    assertEquals(5, servers.maximum());
    assertEquals(2, blueprint.inputs().get("size").options().size());
    assertTrue(blueprint.inputs().get("password").secret());
    assertFalse(servers.secret());
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          ''                                        | The blueprint must have fields
          a: [                                      | not valid YAML (line
          {formatVersion: 2}                        | formatVersion must be 1
          {formatVersion: 1}                        | resources must have at least one VM
          {formatVersion: 1, resource: {}}          | resource is not a known field
          {formatVersion: 1, resources: {a: null}}  | resources.a must have fields
          {formatVersion: 1, resources: {a: {type: network}}} | resources.a.type must be vm
          {formatVersion: 1, resources: {a_b: {type: vm}}} | letters, digits and hyphens
          {formatVersion: 1, formatVersion: 1}      | not valid YAML
          """)
  void rejectsWrongStructure(String yaml, String message) {
    String error = error(yaml);
    assertTrue(error.contains(message), error);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          {type: number}                                | inputs.x.type must be
          {}                                            | inputs.x.type must be
          {type: string, enum: [a]}                     | inputs.x.enum is not a known field
          {type: string, minimum: 1}                    | need type integer
          {type: integer, minimum: 3, maximum: 2}       | greater than maximum
          {type: integer, default: many}                | inputs.x.default must be a whole number
          {type: integer, default: 9, maximum: 5}       | inputs.x.default must be at most 5
          {type: string, default: 5}                    | inputs.x.default must be text
          {type: string, options: [a, b], default: c}   | inputs.x.default must be one of a, b
          {type: string, options: []}                   | inputs.x.options must be a list
          {type: integer, secret: true}                 | secret needs type string
          {type: string, secret: true, default: hunter2} | cannot have a default
          {type: integer, minLength: 1}                 | need type string
          {type: integer, pattern: a}                   | need type string
          {type: string, minLength: -1}                 | minLength must be 0 or more
          {type: string, maxLength: 0}                  | maxLength 1 or more
          {type: string, minLength: 3, maxLength: 2}    | minLength is greater than maxLength
          {type: string, pattern: '['}                  | inputs.x.pattern is not a valid RE2 expression
          {type: string, pattern: '(a)\\1'}             | inputs.x.pattern is not a valid RE2 expression
          {type: string, pattern: '[a-z]+', default: A1} | inputs.x.default must match the pattern [a-z]+
          {type: string, maxLength: 2, default: abc}    | inputs.x.default must have at most 2 characters
          """)
  void rejectsWrongInputs(String input, String message) {
    String error =
        error(
            "{formatVersion: 1, inputs: {x: "
                + input
                + "}, resources: {a: {type: vm, disks: [{sizeGb: 1}]}}}");
    assertTrue(error.contains(message), error);
    assertFalse(error.contains("hunter2"), error);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          cpu: 2                        | resources.web.cpu is not a known field
          cpus: two                     | resources.web.cpus has a value that is not allowed
          cpus: 1.5                     | resources.web.cpus has a value that is not allowed
          networks: [{subnets: a}]      | resources.web.networks[0].subnets is not a known field
          count: ${count.index}         | ${count.index} is not known here
          count: -1                     | resources.web.count must be a whole number
          count: 51                     | at most 50 VMs
          name: ${input.missing}        | resources.web.name: ${input.missing} is not known here
          name: ${inputs.text}          | ${inputs.text} is not known here
          name: web_1                   | a VM name can have up to 63 letters
          """)
  void rejectsWrongVmProperties(String field, String message) {
    String error = error(vm(field));
    assertTrue(error.contains(message), error);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          name: ${input.secret}
          description: the password is ${input.secret}
          customization: {linux: {runcmd: ["echo ${input.secret}"]}}
          """)
  void secretInputsCannotEndUpWhereTheyAreReadable(String field) {
    String error = error(vm(field));
    assertTrue(error.contains("only for a password"), error);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          customization: {linux: {users: [{name: a, password: hunter2}]}}
          customization: {linux: {users: [{name: a, password: "${input.text}"}]}}
          customization: {linux: {users: [{name: a, password: "x${input.secret}"}]}}
          customization: {windows: {adminPassword: hunter2}}
          customization: {windows: {joinDomain: {domain: d, password: hunter2}}}
          """)
  void passwordsMustComeFromSecretInputs(String field) {
    String error = error(vm(field));
    assertTrue(error.contains("secret: true"), error);
    assertFalse(error.contains("hunter2"), error);
  }

  @Test
  void acceptsPasswordsFromSecretInputs() {
    BlueprintParser.parse(
        vm(
            "customization: {windows: {adminPassword: \"${input.secret}\","
                + " joinDomain: {domain: d, password: \"${input.secret}\"}}}"));
  }

  private static final String GROUPED =
      """
      formatVersion: 1
      placementGroups:
        db: {rule: apart, required: true}
        near: {rule: together}
      resources:
        db: {type: vm, count: 3, template: t, placementGroup: %s, cpuType: x86-64-v3,
             devices: [{type: gpu}]}
      """;

  @Test
  void readsPlacementGroupsAndHardware() {
    BlueprintDefinition blueprint = BlueprintParser.parse(GROUPED.formatted("db"));

    assertEquals(
        Map.of(
            "db", new BlueprintDefinition.PlacementGroup(GroupRule.Kind.APART, true),
            "near", new BlueprintDefinition.PlacementGroup(GroupRule.Kind.TOGETHER, false)),
        blueprint.placementGroups());
    assertTrue(blueprint.needsEnterprise());
    // Whether a device is a USB device is only known where it is deployed.
    assertFalse(
        BlueprintParser.parse(
                "{formatVersion: 1, resources: {a: {type: vm, template: t,"
                    + " devices: [{type: dongle}]}}}")
            .needsEnterprise());
    assertFalse(BlueprintParser.parse(WEB_AND_DB).needsEnterprise());
    assertFalse(
        BlueprintParser.parse(
                """
                formatVersion: 1
                placementGroups: {db: {rule: apart}}
                resources: {db: {type: vm, count: 3, template: t, placementGroup: db}}
                """)
            .needsEnterprise());
  }

  @Test
  void aGroupMustBeDeclaredWithAKnownRule() {
    assertTrue(error(GROUPED.formatted("cache")).contains("resources.db.placementGroup: cache"));
    assertTrue(
        error(GROUPED.formatted("db").replace("rule: together", "rule: near"))
            .contains("placementGroups.near.rule must be apart or together"));
    assertTrue(
        error(GROUPED.formatted("db").replace("rule: together", "rule: apart, strict: true"))
            .contains("placementGroups.near.strict is not a known field"));
  }
}
