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
package com.yorel.muxon.services.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Whatever creates a VM or makes one larger checks the quota. So the classes that check it are the
 * ones that must ask {@link Approvals}, and a new one shows up here.
 */
class QuotaCallersAreGovernedTest {

  private static final Pattern QUOTA =
      Pattern.compile("\\.\\s*(checkVmFits|checkVmsFit|checkChangeFits|checkDiskFits)\\(");

  /** Adopting records a VM that already runs, and nobody asked for it to be made. */
  private static final Set<String> NOT_GOVERNED = Set.of("VmAdoptionService");

  @Test
  void everyClassThatChecksTheQuotaAsksForApproval() throws IOException {
    Set<String> checksQuota = new TreeSet<>();
    Set<String> asksForApproval = new TreeSet<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        String source = Files.readString(file);
        String name = file.getFileName().toString().replace(".java", "");
        if (QUOTA.matcher(source).find()) {
          checksQuota.add(name);
        }
        if (source.contains("approvals.admit(")) {
          asksForApproval.add(name);
        }
      }
    }

    checksQuota.removeAll(NOT_GOVERNED);
    assertEquals(
        Set.of("VmBackupService", "VmsService", "VmDayTwoService", "VmHardwareService"),
        checksQuota);
    // LeaseService has no quota to check, and a deployment asks once for all its VMs.
    assertEquals(
        Set.of(
            "BlueprintDeployService",
            "LeaseService",
            "VmBackupService",
            "VmDayTwoService",
            "VmHardwareService",
            "VmsService"),
        asksForApproval);
  }
}
