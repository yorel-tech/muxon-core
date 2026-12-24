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

import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeVpnTunnel;
import com.yorel.muxon.providers.network.EdgeTunnelState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * Loads the tunnels into the strongSwan daemon of the edge machine with {@code swanctl}.
 *
 * <p>Every load replaces the complete configuration, so strongSwan on an edge machine belongs to
 * Muxon alone. Nothing here runs while no VPC has a tunnel.
 */
final class VpnApplicator {

  private final CommandRunner runner;
  private final Path directory;

  /** {@code directory} holds the configuration while it is loaded; null means the temp folder. */
  VpnApplicator(CommandRunner runner, Path directory) {
    this.runner = runner;
    this.directory = directory;
  }

  static boolean used(List<EdgeDesiredState> states) {
    return states.stream().anyMatch(state -> !VpnRenderer.tunnels(state).isEmpty());
  }

  /** Fails before anything is changed when strongSwan is missing or stopped. */
  void check() {
    swanctl("strongSwan does not answer on this edge machine", "--stats");
  }

  void apply(List<EdgeDesiredState> states, ToIntFunction<UUID> tables) {
    Path file = null;
    try {
      // Created with access for the owner only, because it holds the pre-shared keys.
      file =
          directory == null
              ? Files.createTempFile("muxon-vpn-", ".conf")
              : Files.createTempFile(directory, "muxon-vpn-", ".conf");
      Files.writeString(file, VpnRenderer.swanctl(states, tables));
      swanctl(
          "strongSwan refused the tunnels",
          "--load-all",
          "--clear",
          "--noprompt",
          "--file",
          file.toString());
    } catch (IOException e) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED,
          "unable to write the VPN configuration: " + e.getMessage());
    } finally {
      delete(file);
    }
  }

  /** Loads the tunnels again if strongSwan lost them, for example because it was restarted. */
  void repair(List<EdgeDesiredState> states, ToIntFunction<UUID> tables) {
    String loaded = swanctl("strongSwan does not answer", "--list-conns", "--raw");
    for (EdgeDesiredState state : states) {
      for (EdgeVpnTunnel tunnel : VpnRenderer.tunnels(state)) {
        if (!loaded.contains(VpnRenderer.name(tunnel.tunnelId()) + " {")) {
          apply(states, tables);
          return;
        }
      }
    }
  }

  /** A tunnel is up when each of its remote networks has an installed IPsec connection. */
  List<EdgeTunnelState> observe(List<EdgeDesiredState> states) {
    String connections = swanctl("strongSwan does not answer", "--list-sas", "--raw");
    List<EdgeTunnelState> observed = new ArrayList<>();
    for (EdgeDesiredState state : states) {
      for (EdgeVpnTunnel tunnel : VpnRenderer.tunnels(state)) {
        boolean up =
            tunnel.remoteCidrs().stream()
                .allMatch(remote -> installed(connections, VpnRenderer.child(tunnel, remote)));
        observed.add(new EdgeTunnelState(tunnel.tunnelId(), up));
      }
    }
    return observed;
  }

  private static boolean installed(String connections, String child) {
    return Pattern.compile("\\bname=" + Pattern.quote(child) + " [^{}]*\\bstate=INSTALLED\\b")
        .matcher(connections)
        .find();
  }

  private String swanctl(String failure, String... arguments) {
    List<String> argv = new ArrayList<>();
    argv.add("swanctl");
    argv.addAll(List.of(arguments));
    CommandRunner.Result result = runner.run(argv, null);
    if (result.exitCode() != 0) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED, failure + ": " + lastLine(result.stderr()));
    }
    return result.stdout();
  }

  /** swanctl prints many harmless plugin warnings before the line that matters. */
  private static String lastLine(String text) {
    String trimmed = text == null ? "" : text.strip();
    String line = trimmed.substring(trimmed.lastIndexOf('\n') + 1);
    return line.isEmpty() ? "swanctl failed" : line;
  }

  private static void delete(Path file) {
    if (file != null) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException e) {
        throw new EdgeAgentException(
            EdgeAgentException.Reason.APPLY_FAILED,
            "unable to delete the VPN configuration: " + e.getMessage());
      }
    }
  }
}
