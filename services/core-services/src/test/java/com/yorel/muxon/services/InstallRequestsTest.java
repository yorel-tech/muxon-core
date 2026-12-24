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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.api.model.AnswerFile;
import com.yorel.muxon.api.model.VmCreateRequest;
import com.yorel.muxon.api.model.VmCustomizationSpec;
import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.common.MuxonCryptoConfigUtil;
import com.yorel.muxon.customization.model.InstallSpec;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class InstallRequestsTest {

  private static final String TOML = "[global]\nroot-password = \"s3cret-pw\"\n";

  @BeforeEach
  void setKey() {
    EncryptionUtil.setKey(MuxonCryptoConfigUtil.generateEncryptionKey("local", 19, "passphrase"));
  }

  @Test
  void storesTheAnswerFileEncrypted() {
    InstallSpec install = InstallRequests.from(request(AnswerFile.FormatEnum.PROXMOX, TOML));

    assertFalse(install.answerFile().content().contains("s3cret-pw"));
    assertEquals(TOML, EncryptionUtil.decrypt(install.answerFile().content()));
  }

  @Test
  void doesNotQuoteAnInvalidFileInTheError() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                InstallRequests.from(
                    request(AnswerFile.FormatEnum.PROXMOX, "root-password = s3cret-pw")));

    assertTrue(e.getMessage().contains("not valid TOML"), e.getMessage());
    assertFalse(e.getMessage().contains("s3cret"), e.getMessage());
  }

  @Test
  void acceptsAKickstartFileAsItIs() {
    InstallRequests.from(request(AnswerFile.FormatEnum.KICKSTART, "rootpw --iscrypted x\n%end"));
  }

  @Test
  void rejectsCombinationsThatCannotWork() {
    VmCreateRequest withoutIso = request(AnswerFile.FormatEnum.KICKSTART, "text");
    withoutIso.setInstallIsoContentItemId(null);
    VmCreateRequest withTemplate = request(AnswerFile.FormatEnum.KICKSTART, "text");
    withTemplate.setContentItemId(UUID.randomUUID());
    VmCreateRequest withCustomization = request(AnswerFile.FormatEnum.KICKSTART, "text");
    withCustomization.setCustomization(new VmCustomizationSpec());

    for (VmCreateRequest r : new VmCreateRequest[] {withoutIso, withTemplate, withCustomization}) {
      assertThrows(IllegalArgumentException.class, () -> InstallRequests.from(r));
    }
  }

  @Test
  void isNothingForAnOrdinaryCreate() {
    assertNull(InstallRequests.from(new VmCreateRequest()));
  }

  private static VmCreateRequest request(AnswerFile.FormatEnum format, String content) {
    VmCreateRequest request = new VmCreateRequest();
    request.setInstallIsoContentItemId(UUID.randomUUID());
    AnswerFile answer = new AnswerFile();
    answer.setFormat(format);
    answer.setContent(content);
    request.setAnswerFile(answer);
    return request;
  }
}
