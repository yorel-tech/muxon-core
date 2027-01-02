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
package com.yorel.muxon.providers.libvirt;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;

class LibvirtMarkTest {

  private static final int DESCRIPTION = 0;
  private static final int TITLE = 1;
  private static final int CONFIG = 2;
  private static final int LIVE_AND_CONFIG = 3;

  private final Domain domain = mock(Domain.class);

  @Test
  void aVmWithoutTitleGetsBoth() throws LibvirtException {
    when(domain.isActive()).thenReturn(1);
    when(domain.getMetadata(anyInt(), any(), anyInt())).thenThrow(mock(LibvirtException.class));

    LibvirtMark.put(domain);

    verify(domain).setMetadata(TITLE, LibvirtMark.TITLE, null, null, LIVE_AND_CONFIG);
    verify(domain).setMetadata(DESCRIPTION, LibvirtMark.NOTE, null, null, LIVE_AND_CONFIG);
  }

  @Test
  void whatOthersWroteStays() throws LibvirtException {
    when(domain.getMetadata(TITLE, null, CONFIG)).thenReturn("Web server");
    when(domain.getMetadata(DESCRIPTION, null, CONFIG)).thenReturn("Ask Ann");

    LibvirtMark.put(domain);

    verify(domain).setMetadata(DESCRIPTION, LibvirtMark.NOTE + "\nAsk Ann", null, null, CONFIG);
    verify(domain, never()).setMetadata(eq(TITLE), any(), any(), any(), anyInt());
  }

  @Test
  void aMarkedVmIsLeftAlone() throws LibvirtException {
    when(domain.getMetadata(TITLE, null, CONFIG)).thenReturn(LibvirtMark.TITLE);
    when(domain.getMetadata(DESCRIPTION, null, CONFIG)).thenReturn(LibvirtMark.NOTE);

    LibvirtMark.put(domain);

    verify(domain, never()).setMetadata(anyInt(), any(), any(), any(), anyInt());
  }
}
