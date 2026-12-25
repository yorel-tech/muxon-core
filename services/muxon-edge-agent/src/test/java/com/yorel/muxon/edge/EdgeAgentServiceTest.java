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
package com.yorel.muxon.edge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Generation gating: untrusted callers and stale generations do not touch nft or routes. */
class EdgeAgentServiceTest {

  private final RecordingRunner runner = new RecordingRunner();
  private final EdgeAgentService service =
      new EdgeAgentService(
          new EdgeIdentityGate(Set.of("edge-trusted")),
          new GenerationStore(),
          new NftablesApplicator(runner),
          new DataplaneApplicator(runner),
          new EdgeLinks(runner),
          new VpnApplicator(runner, null));

  @Test
  void untrustedIdentityIsRejectedBeforeAnyCommand() {
    EdgeAgentException error =
        assertThrows(EdgeAgentException.class, () -> service.apply("intruder", state(1)));
    assertEquals(EdgeAgentException.Reason.UNTRUSTED, error.reason());
    assertTrue(runner.calls.isEmpty());
    assertEquals(0L, service.observe("edge-trusted", vpc()));
  }

  @Test
  void staleGenerationIsRejectedAndActiveGenerationStays() {
    service.apply("edge-trusted", state(1));
    service.apply("edge-trusted", state(2));
    int before = runner.calls.size();
    EdgeAgentException error =
        assertThrows(EdgeAgentException.class, () -> service.apply("edge-trusted", state(1)));
    assertEquals(EdgeAgentException.Reason.STALE_GENERATION, error.reason());
    assertEquals(before, runner.calls.size());
    assertEquals(2L, service.observe("edge-trusted", vpc()));
  }

  @Test
  void repeatingTheActiveGenerationIsANoOp() {
    service.apply("edge-trusted", state(1));
    int before = runner.calls.size();
    var result = service.apply("edge-trusted", state(1));
    assertFalse(result.changed());
    assertEquals(before, runner.calls.size());
  }

  @Test
  void applyChecksNftSyntaxBeforeInstallingAndRollbackRestoresPrevious() {
    service.apply("edge-trusted", state(1));
    assertTrue(runner.calls.stream().anyMatch(argv -> argv.contains("-c")));
    assertTrue(runner.calls.stream().anyMatch(argv -> argv.contains("-f") && !argv.contains("-c")));
    service.apply("edge-trusted", state(2));
    var rolled = service.rollback("edge-trusted", vpc());
    assertTrue(rolled.changed());
    assertEquals(1L, rolled.appliedGeneration());
    assertEquals(1L, service.observe("edge-trusted", vpc()));
  }

  @Test
  void renderedRulesStayInsideTheMuxonTable() {
    service.apply("edge-trusted", state(1));
    assertTrue(runner.scripts.stream().allMatch(script -> !script.contains("flush ruleset")));
    assertTrue(runner.scripts.stream().allMatch(script -> script.contains("inet muxon")));
  }

  @Test
  void restartReinstallsSavedStateAndKeepsTheGeneration(@TempDir Path directory)
      throws IOException {
    Path file = directory.resolve("generations.json");
    agent(file, runner).apply("edge-trusted", state(4));
    // The file can hold pre-shared keys.
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    RecordingRunner afterRestart = new RecordingRunner();
    EdgeAgentService restarted = agent(file, afterRestart);
    restarted.restore();
    assertEquals(4L, restarted.observe("edge-trusted", vpc()));
    assertTrue(afterRestart.calls.stream().anyMatch(argv -> argv.contains("vrf")));
    assertTrue(afterRestart.scripts.stream().anyMatch(script -> script.contains("10.20.0.0/24")));
  }

  @Test
  void anEmptyStateRemovesWhatTheVpcHad() {
    service.apply("edge-trusted", state(1));
    runner.calls.clear();
    service.apply(
        "edge-trusted",
        new EdgeDesiredState(
                vpc(),
                state(1).edgeNodeId(),
                2,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of())
            .withDigest());
    assertTrue(
        runner.calls.contains(List.of("ip", "link", "del", EdgeNames.vrf(vpc()))),
        runner.calls.toString());
    assertFalse(runner.scripts.getLast().contains("10.20.0.0/24"));
  }

  private static EdgeAgentService agent(Path file, RecordingRunner runner) {
    return new EdgeAgentService(
        new EdgeIdentityGate(Set.of("edge-trusted")),
        new GenerationStore(file),
        new NftablesApplicator(runner),
        new DataplaneApplicator(runner),
        new EdgeLinks(runner),
        new VpnApplicator(runner, null));
  }

  private static EdgeDesiredState state(long generation) {
    UUID subnet = UUID.fromString("33333333-3333-3333-3333-333333333333");
    return new EdgeDesiredState(
            vpc(),
            UUID.fromString("22222222-2222-2222-2222-222222222222"),
            generation,
            null,
            List.of(
                new EdgeDesiredState.EdgeSubnetAttachment(
                    subnet, "10.20.0.0/24", "10.20.0.1", null)),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of())
        .withDigest();
  }

  private static UUID vpc() {
    return UUID.fromString("11111111-1111-1111-1111-111111111111");
  }

  private static final class RecordingRunner implements CommandRunner {
    private final List<List<String>> calls = new ArrayList<>();
    private final List<String> scripts = new ArrayList<>();

    @Override
    public Result run(List<String> argv, String stdin) {
      calls.add(List.copyOf(argv));
      if (argv.contains("-f")) {
        try {
          scripts.add(
              java.nio.file.Files.readString(java.nio.file.Path.of(argv.get(argv.size() - 1))));
        } catch (Exception e) {
          scripts.add("");
        }
      }
      return new Result(0, "", "");
    }
  }

  @Test
  void anAddressThatIsNotIpv4NeverReachesTheFirewall() {
    EdgeDesiredState base = state(1);
    EdgeDesiredState forged =
        new EdgeDesiredState(
            base.vpcId(),
            base.edgeNodeId(),
            1,
            null,
            base.subnets(),
            base.routes(),
            List.of(
                new EdgeDesiredState.EdgeFloatingIp(
                    UUID.randomUUID(), "203.0.113.5", "10.20.0.5; flush ruleset", null)),
            List.of(),
            List.of(),
            List.of());
    EdgeAgentException error =
        assertThrows(EdgeAgentException.class, () -> service.apply("edge-trusted", forged));
    assertEquals(EdgeAgentException.Reason.INVALID, error.reason());
    assertTrue(runner.calls.isEmpty());
  }
}
