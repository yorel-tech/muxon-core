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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Runs a command and returns its exit code plus captured output. */
public interface CommandRunner {

  record Result(int exitCode, String stdout, String stderr) {}

  Result run(List<String> argv, String stdin);

  static CommandRunner process() {
    return (argv, stdin) -> {
      ProcessBuilder builder = new ProcessBuilder(argv);
      builder.redirectErrorStream(false);
      try {
        Process process = builder.start();
        if (stdin != null) {
          process.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        process.getOutputStream().close();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        return new Result(code, stdout, stderr);
      } catch (IOException e) {
        return new Result(127, "", e.getMessage() == null ? "command failed" : e.getMessage());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new Result(130, "", "interrupted");
      }
    };
  }

  /** Writes {@code body} to a temp file and passes that path as the last argument. */
  static Path writeTemp(String body) {
    try {
      Path file = Files.createTempFile("muxon-edge-", ".txt");
      Files.writeString(file, body);
      return file;
    } catch (IOException e) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED, "unable to stage edge script: " + e.getMessage());
    }
  }
}
