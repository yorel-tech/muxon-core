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
package com.yorel.muxon.services.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.VmAction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Whatever changes a VM asks the worker to do it. So these are all the changes there are, and a new
 * one shows up here: either it asks {@link VmActions} or it is listed as open.
 */
class VmChangesAskThePolicyTest {

  private static final Pattern WORKER_CALL =
      Pattern.compile("\\b(?:vmWorkflowStub|workflow)\\s*\\.\\s*(\\w+)\\(");

  private static final Map<String, VmAction> GOVERNED =
      Map.of(
          "restoreVM", VmAction.SNAPSHOTS,
          "resizeVM", VmAction.RESIZE,
          "changeDevice", VmAction.DISKS,
          "createVMSnapshot", VmAction.SNAPSHOTS,
          "deleteVMSnapshot", VmAction.SNAPSHOTS,
          "revertVMSnapshot", VmAction.SNAPSHOTS,
          "attachIso", VmAction.ISO,
          "detachIso", VmAction.ISO,
          "publishVMTemplate", VmAction.PUBLISH_TEMPLATE,
          "deleteVM", VmAction.DELETE);

  /** A blueprint cannot close these. */
  private static final Set<String> OPEN =
      Set.of(
          "createVM",
          "powerOnVM",
          "powerOffVM",
          "restartVM",
          "suspendVM",
          "resumeVM",
          "backUpVM",
          "deleteVMBackup",
          "moveVM");

  @Test
  void everyChangeOfAVmAsksOrIsListedAsOpen() throws IOException {
    Map<String, String> callers = new TreeMap<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        String source = Files.readString(file);
        Matcher call = WORKER_CALL.matcher(source);
        while (source.contains("VMWorkflowServiceGrpc") && call.find()) {
          callers.put(call.group(1), source);
        }
      }
    }

    Set<String> known = new TreeSet<>(OPEN);
    known.addAll(GOVERNED.keySet());
    assertEquals(known, callers.keySet());
    GOVERNED.forEach(
        (call, action) ->
            assertTrue(
                callers.get(call).contains("actions.check(")
                    && callers.get(call).contains("VmAction." + action.name()),
                call));
    assertTrue(callers.get("changeDevice").contains("VmAction.NETWORK_CARDS"));
  }
}
