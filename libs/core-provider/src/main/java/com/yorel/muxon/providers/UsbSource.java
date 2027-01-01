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
package com.yorel.muxon.providers;

/**
 * Tells USB devices from PCI devices wherever both have one field for what the hypervisor calls
 * them. USB has {@code usb:} before the name, because a PCI and a USB mapping of Proxmox can have
 * the same name.
 */
public final class UsbSource {

  private static final String PREFIX = "usb:";

  private UsbSource() {}

  public static boolean isUsb(String source) {
    return source != null && source.startsWith(PREFIX);
  }

  public static String of(String name) {
    return PREFIX + name;
  }

  /** What the hypervisor calls it, for USB and PCI. */
  public static String name(String source) {
    return isUsb(source) ? source.substring(PREFIX.length()) : source;
  }
}
