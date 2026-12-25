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
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeSubnetAttachment;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives each tenant interface its Muxon name.
 *
 * <p>The control plane knows a NIC by its MAC address; the guest kernel picks the interface name.
 * This class finds the interface by MAC and renames it, or adds the VLAN interface when the NIC is
 * a trunk. An interface that already has its name is left alone.
 */
final class EdgeLinks {

  private static final Pattern ATTACHMENT =
      Pattern.compile("mac=([0-9A-Fa-f:]{17})(?:,vlan=(\\d{1,4}))?");
  private static final Pattern LINK = Pattern.compile("^\\d+: ([^:@]+)(?:@\\S+)?: .*$");

  private final CommandRunner runner;

  EdgeLinks(CommandRunner runner) {
    this.runner = runner;
  }

  static Integer vlan(EdgeSubnetAttachment subnet) {
    Matcher matcher = matcher(subnet);
    return matcher == null || matcher.group(2) == null ? null : Integer.valueOf(matcher.group(2));
  }

  void prepare(EdgeDesiredState state) {
    for (EdgeSubnetAttachment subnet : state.subnets()) {
      Matcher attachment = matcher(subnet);
      String name = NftablesRenderer.deviceName(subnet);
      if (attachment == null
          || runner.run(List.of("ip", "-o", "link", "show", "dev", name), null).exitCode() == 0) {
        continue;
      }
      String device = deviceWithMac(attachment.group(1));
      if (attachment.group(2) != null) {
        run("ip", "link", "set", device, "up");
        run(
            "ip",
            "link",
            "add",
            "link",
            device,
            "name",
            name,
            "type",
            "vlan",
            "id",
            attachment.group(2));
      } else {
        run("ip", "link", "set", device, "down");
        run("ip", "link", "set", device, "name", name);
      }
    }
  }

  private String deviceWithMac(String mac) {
    String listing = runner.run(List.of("ip", "-o", "link", "show"), null).stdout();
    for (String line : listing.split("\n")) {
      Matcher link = LINK.matcher(line.replace("\\", " "));
      // A VLAN interface repeats the MAC of its trunk and is listed with "name@trunk".
      if (link.matches()
          && !line.split(": ")[1].contains("@")
          && line.toLowerCase().contains("link/ether " + mac.toLowerCase())) {
        return link.group(1);
      }
    }
    throw new EdgeAgentException(
        EdgeAgentException.Reason.APPLY_FAILED, "no interface with MAC address " + mac + " yet");
  }

  private void run(String... argv) {
    CommandRunner.Result result = runner.run(List.of(argv), null);
    if (result.exitCode() != 0) {
      throw new EdgeAgentException(
          EdgeAgentException.Reason.APPLY_FAILED,
          "interface setup failed: " + String.join(" ", argv) + ": " + result.stderr());
    }
  }

  private static Matcher matcher(EdgeSubnetAttachment subnet) {
    if (subnet.providerAttachment() == null) {
      return null;
    }
    Matcher matcher = ATTACHMENT.matcher(subnet.providerAttachment());
    return matcher.matches() ? matcher : null;
  }
}
