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

import org.libvirt.Domain;
import org.libvirt.LibvirtException;

/** The title and description that tell people at the host that Muxon manages a VM. */
final class LibvirtMark {

  static final String TITLE = "Managed by Muxon";
  static final String NOTE =
      "Managed by Muxon. Do not move, change or delete this VM here. Use Muxon instead.";

  // VIR_DOMAIN_METADATA_DESCRIPTION, VIR_DOMAIN_METADATA_TITLE
  private static final int DESCRIPTION_KIND = 0;
  private static final int TITLE_KIND = 1;
  // VIR_DOMAIN_AFFECT_LIVE, VIR_DOMAIN_AFFECT_CONFIG
  private static final int LIVE = 1;
  private static final int CONFIG = 2;

  private LibvirtMark() {}

  /** Keeps a title and description that somebody else gave the VM. */
  static void put(Domain domain) throws LibvirtException {
    int where = domain.isActive() == 1 ? LIVE | CONFIG : CONFIG;
    if (read(domain, TITLE_KIND) == null) {
      domain.setMetadata(TITLE_KIND, TITLE, null, null, where);
    }
    String description = read(domain, DESCRIPTION_KIND);
    if (description == null) {
      domain.setMetadata(DESCRIPTION_KIND, NOTE, null, null, where);
    } else if (!description.contains(NOTE)) {
      domain.setMetadata(DESCRIPTION_KIND, NOTE + "\n" + description, null, null, where);
    }
  }

  private static String read(Domain domain, int kind) {
    try {
      String text = domain.getMetadata(kind, null, CONFIG);
      return text == null || text.isBlank() ? null : text;
    } catch (LibvirtException e) {
      // That is how libvirt says that there is none.
      return null;
    }
  }
}
