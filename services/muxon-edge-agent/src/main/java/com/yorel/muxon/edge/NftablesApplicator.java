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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Checks then installs a Muxon-scoped nftables script. {@code nft -c} is syntax-only; a failed
 * check never reaches {@code nft -f}.
 */
public final class NftablesApplicator {

  private final CommandRunner runner;

  public NftablesApplicator(CommandRunner runner) {
    this.runner = runner;
  }

  public void check(String script) {
    NftablesRenderer.requireMuxonScoped(script);
    runNft(script, true);
  }

  public void apply(String script) {
    NftablesRenderer.requireMuxonScoped(script);
    runNft(script, false);
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      file.toFile().deleteOnExit();
    }
  }

  private void runNft(String script, boolean checkOnly) {
    Path file = CommandRunner.writeTemp(script);
    List<String> argv =
        checkOnly
            ? List.of("nft", "-c", "-f", file.toString())
            : List.of("nft", "-f", file.toString());
    CommandRunner.Result result;
    try {
      result = runner.run(argv, null);
    } finally {
      deleteQuietly(file);
    }
    if (result.exitCode() != 0) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED,
          "nft " + (checkOnly ? "check" : "apply") + " failed: " + trim(result.stderr()));
    }
  }

  private static String trim(String stderr) {
    if (stderr == null || stderr.isBlank()) {
      return "nft rejected the Muxon table";
    }
    String oneLine = stderr.replace('\n', ' ').trim();
    return oneLine.length() > 240 ? oneLine.substring(0, 240) : oneLine;
  }
}
