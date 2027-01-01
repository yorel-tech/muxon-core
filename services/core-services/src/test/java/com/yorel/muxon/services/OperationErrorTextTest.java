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
package com.yorel.muxon.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yorel.muxon.db.placement.Refusal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class OperationErrorTextTest {

  public static final String UNKNOWN = OperationErrorText.UNKNOWN;

  private final InfrastructureAccess access = mock(InfrastructureAccess.class);
  private final OperationErrorText text = new OperationErrorText(access);

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '"',
      textBlock =
          """
          ISO detach failed: 500 can't lock file '/var/lock/qemu-server/lock-102.conf' - got timeout | locked by another operation
          Proxmox VM start failed: VM is locked (backup)                      | locked by another operation
          write error: No space left on device /mnt/pve/nfs01                 | not enough storage space
          Proxmox VM start failed: cannot allocate memory on pve1             | not enough memory
          Proxmox API timed out for /nodes/pve1/qemu/102/config               | took too long
          Proxmox task UPID:pve1:0003:qmstart:102 still running after deadline | took too long
          Proxmox API unreachable: Connection refused: /192.168.0.11:8006     | could not be reached
          Failed to connect to Proxmox: pve1.example.com                      | could not be reached
          Template export is not implemented for Proxmox                      | not supported
          VM is already running                                               | already running
          """)
  void tenantGetsAnExplanationWithoutTheOriginal(String error, String expected) {
    String shown = text.forCaller(error);

    assertEquals(true, shown.contains(expected), shown);
    for (String secret : new String[] {"pve", "102", "192.168", "/", "Proxmox"}) {
      assertEquals(false, shown.contains(secret), shown);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "Proxmox API 500 for /nodes/pve1/qemu/102: volume 'local:iso/x.iso' does not exist",
    "VM 102 not found on the Proxmox cluster",
    "Provider pool path is not a directory: /srv/pool1",
  })
  void tenantGetsNothingOfAnUnknownError(String error) {
    assertEquals(OperationErrorText.UNKNOWN, text.forCaller(error));
  }

  @Test
  void systemAdministratorGetsTheOriginal() {
    when(access.isAllowed()).thenReturn(true);

    assertEquals("VM 102 failed on pve1", text.forCaller("VM 102 failed on pve1"));
  }

  @Test
  void aRunningBackupIsNamedAsTheReason() {
    assertEquals(
        "A backup of this VM is running. Try again when it is done.",
        text.forCaller("A backup of this VM is running. Try again when it is done."));
  }

  @Test
  void noErrorStaysNoError() {
    assertNull(text.forCaller(null));
    assertEquals("", text.forCaller(""));
  }

  @Test
  void aTenantReadsWhichRuleKeptAVmFromBeingPlacedButNoServer() {
    String error =
        new Refusal(
                "web",
                Map.of("pve1", List.of(new Refusal.Broken(Refusal.Rule.CPU_TYPE, "x86-64-v3"))))
            .textForAdministrator();

    assertEquals(
        "No server can run the VM \"web\": no server fits the CPU type \"x86-64-v3\".",
        text.forCaller(error));
    when(access.isAllowed()).thenReturn(true);
    assertEquals(error, text.forCaller(error));
  }
}
