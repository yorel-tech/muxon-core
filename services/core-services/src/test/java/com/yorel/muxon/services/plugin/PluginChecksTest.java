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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.Empty;
import com.yorel.muxon.grpc.plugin.v1.CheckApprover;
import com.yorel.muxon.grpc.plugin.v1.CheckDecision;
import com.yorel.muxon.grpc.plugin.v1.CheckNote;
import com.yorel.muxon.grpc.plugin.v1.CheckNoteLevel;
import com.yorel.muxon.grpc.plugin.v1.CheckResponse;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginUnavailableException;
import com.yorel.muxon.services.plugin.PluginChecks.Approver;
import com.yorel.muxon.services.plugin.PluginChecks.Decision;
import com.yorel.muxon.services.plugin.PluginChecks.Note;
import com.yorel.muxon.services.plugin.PluginChecks.Question;
import com.yorel.muxon.services.plugin.PluginChecks.Result;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PluginChecksTest {

  private final PluginConnections connections = mock(PluginConnections.class);

  private static Question question(String kind) {
    return new Question(kind, UUID.randomUUID(), Set.of(), true, false, Empty.getDefaultInstance());
  }

  private List<Result> ask(String kind, ActivePlugin... plugins) {
    return new PluginChecks(TestPlugins.active(plugins), connections).ask(question(kind));
  }

  private Result answerOf(CheckResponse.Builder response) {
    when(connections.call(any(), eq(Kind.CHECK), eq(PluginChecks.TIME_LIMIT), any(), any()))
        .thenReturn(response.build());
    return ask("VM_CREATE", TestPlugins.plugin("limits", false, "request-check")).getFirst();
  }

  @ParameterizedTest
  @EnumSource(
      value = CheckDecision.class,
      names = {"ALLOW", "REFUSE"})
  void anAnswerComesBack(CheckDecision decision) {
    Result result =
        answerOf(
            CheckResponse.newBuilder()
                .setDecision(decision)
                .setCode("C")
                .setReason("Why")
                .addNotes(
                    CheckNote.newBuilder()
                        .setLabel("Budget")
                        .setText("90 %")
                        .setLevel(CheckNoteLevel.WARNING)));

    assertEquals(Decision.valueOf(decision.name()), result.answer().decision());
    assertEquals("Why", result.answer().reason());
    assertEquals(List.of(new Note("Budget", "90 %", true)), result.answer().notes());
  }

  @Test
  void anApprovalNamesWhoDecides() {
    Result result =
        answerOf(
            CheckResponse.newBuilder()
                .setDecision(CheckDecision.NEEDS_APPROVAL)
                .setApprover(CheckApprover.PLATFORM));
    assertEquals(Approver.PLATFORM, result.answer().approver());

    assertFalse(
        answerOf(CheckResponse.newBuilder().setDecision(CheckDecision.NEEDS_APPROVAL)).answered());
  }

  @Test
  void aWrongAnswerIsNoAnswer() {
    assertFalse(answerOf(CheckResponse.newBuilder()).answered());
    Result unknown = answerOf(CheckResponse.newBuilder().setDecisionValue(99));
    assertFalse(unknown.answered());
    assertTrue(unknown.problem().contains("not valid"));
  }

  @Test
  void aPluginThatIsSlowOrNotCalledCountsAsNotAnswering() {
    when(connections.call(any(), eq(Kind.CHECK), any(), any(), any()))
        .thenThrow(new PluginUnavailableException("slow"));

    Result result =
        ask("VM_CREATE", TestPlugins.plugin("limits", false, "request-check")).getFirst();
    assertFalse(result.answered());
    assertEquals("slow", result.problem());
  }

  @Test
  void aDegradedPluginIsNotSkipped() {
    List<Result> results = ask("VM_CREATE", TestPlugins.plugin("limits", true, "request-check"));

    assertEquals(1, results.size());
    assertFalse(results.getFirst().answered());
    verify(connections, never()).call(any(), any(), any(), any(), any());
  }

  @Test
  void onlyPluginsThatNameTheKindAndWereAcceptedAreAsked() {
    assertEquals(List.of(), ask("VM_RESIZE", TestPlugins.plugin("limits", false, "request-check")));
    assertEquals(List.of(), ask("VM_CREATE", TestPlugins.plugin("limits", false, "api")));
    verify(connections, never()).call(any(), any(), any(), any(), any());
  }

  @Test
  void severalPluginsAreAskedAndComeBackByName() {
    when(connections.call(any(), eq(Kind.CHECK), any(), any(), any()))
        .thenReturn(CheckResponse.newBuilder().setDecision(CheckDecision.ALLOW).build());

    List<Result> results =
        ask(
            "VM_CREATE",
            TestPlugins.plugin("second", false, "request-check"),
            TestPlugins.plugin("first", true, "request-check"));

    assertEquals(List.of("first", "second"), results.stream().map(Result::plugin).toList());
    assertFalse(results.getFirst().answered());
    assertTrue(results.getLast().answered());
  }
}
