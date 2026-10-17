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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.yorel.muxon.edge.IpvsRenderer.VirtualService;
import com.yorel.muxon.providers.network.EdgeDesiredState;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeListener;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeLoadBalancer;
import com.yorel.muxon.providers.network.EdgeDesiredState.EdgeTarget;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** IPVS generation planning and a container network namespace that can run ipvsadm. */
class EdgeIpvsTest {

  private static final UUID VPC = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID EDGE = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID LB = UUID.fromString("66666666-6666-6666-6666-666666666666");

  @TempDir Path temp;

  @Test
  void retryAndRemovalDoNotDuplicateOrOrphanServices() {
    List<VirtualService> first = IpvsRenderer.render(List.of(state(true)));
    List<VirtualService> second = IpvsRenderer.render(List.of(state(false)));
    List<List<String>> create = IpvsPlanner.plan(List.of(), first);
    List<List<String>> retry = IpvsPlanner.plan(first, first);
    List<List<String>> remove = IpvsPlanner.plan(first, second);
    assertTrue(retry.isEmpty());
    assertTrue(create.stream().anyMatch(argv -> argv.contains("-A") && argv.contains("-t")));
    assertTrue(create.stream().anyMatch(argv -> argv.contains("-u")));
    assertTrue(create.stream().noneMatch(argv -> argv.contains("10.0.8.12:9001")));
    assertTrue(remove.stream().anyMatch(argv -> argv.contains("-d")));
    assertTrue(remove.stream().noneMatch(argv -> argv.contains("-C")));
    assertTrue(remove.stream().noneMatch(argv -> argv.contains("10.9.9.9:53")));
    assertThrows(
        EdgeAgentException.class,
        () ->
            IpvsRenderer.render(
                List.of(
                    stateWith(
                        new EdgeListener("HTTP", 80, 80, List.of(new EdgeTarget("10.0.8.10", 80, 1)))))));
  }

  @Test
  void connectionsReachOnlyHealthyTargets() throws Exception {
    assumeTrue(commandExists("docker") && commandExists("ipvsadm"));
    List<VirtualService> first = IpvsRenderer.render(List.of(state(true)));
    List<VirtualService> trimmed = IpvsRenderer.render(List.of(state(false)));
    StringBuilder bash = new StringBuilder();
    bash.append("set -eu\n");
    bash.append("ip link set lo up\n");
    bash.append("ip addr add 10.0.8.5/32 dev lo\n");
    bash.append("ip addr add 10.0.8.10/32 dev lo\n");
    bash.append("ip addr add 10.0.8.11/32 dev lo\n");
    bash.append("ip addr add 10.0.8.12/32 dev lo\n");
    bash.append("(while true; do echo A | nc -l -s 10.0.8.10 -p 9001 -N; done) >/tmp/a.log 2>&1 &\n");
    bash.append("(while true; do echo B | nc -l -s 10.0.8.11 -p 9001 -N; done) >/tmp/b.log 2>&1 &\n");
    bash.append("(while true; do echo C | nc -l -s 10.0.8.12 -p 9001 -N; done) >/tmp/c.log 2>&1 &\n");
    bash.append("sleep 0.3\n");
    append(bash, IpvsPlanner.plan(List.of(), first));
    append(bash, IpvsPlanner.plan(first, first));
    bash.append("ipvsadm -A -u 10.9.9.9:53 -s rr\n");
    bash.append("replies=\n");
    bash.append("for i in 1 2 3 4; do replies=\"$replies$(nc -w 1 10.0.8.5 80 || true)\"; done\n");
    bash.append("printf '%s' \"$replies\" | grep -q A\n");
    bash.append("printf '%s' \"$replies\" | grep -q B\n");
    bash.append("printf '%s' \"$replies\" | grep -q C && exit 1 || true\n");
    bash.append("ipvsadm -Ln | grep -q UDP\n");
    append(bash, IpvsPlanner.plan(first, trimmed));
    bash.append("ipvsadm -Ln | grep -q 10.0.8.11 && exit 1 || true\n");
    bash.append("ipvsadm -Ln | grep -q 10.0.8.10\n");
    bash.append("ipvsadm -Ln | grep -q 10.9.9.9\n");
    bash.append("test \"$(ipvsadm -Ln | grep -c 10.0.8.5:80)\" = 1\n");
    Path script = temp.resolve("ipvs.sh");
    Files.writeString(script, bash.toString());
    assertEquals(0, docker(script));
  }

  private static void append(StringBuilder bash, List<List<String>> commands) {
    for (List<String> argv : commands) {
      bash.append(String.join(" ", argv)).append('\n');
    }
  }

  private static EdgeDesiredState state(boolean includeSecond) {
    EdgeTarget healthy = new EdgeTarget("10.0.8.10", 9001, 1);
    EdgeTarget other = new EdgeTarget("10.0.8.11", 9001, includeSecond ? 1 : 0);
    EdgeTarget down = new EdgeTarget("10.0.8.12", 9001, 0);
    return stateWith(
        new EdgeListener("TCP", 80, 9001, List.of(healthy, other, down)),
        new EdgeListener("UDP", 53, 53, List.of(new EdgeTarget("10.0.8.10", 53, 1))));
  }

  private static EdgeDesiredState stateWith(EdgeListener... listeners) {
    return new EdgeDesiredState(
        VPC,
        EDGE,
        1,
        null,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(new EdgeLoadBalancer(LB, "INTERNAL", "10.0.8.5", List.of(listeners))));
  }

  private static boolean commandExists(String name) throws Exception {
    Process process = new ProcessBuilder("bash", "-lc", "command -v " + name).start();
    return process.waitFor() == 0;
  }

  private static int docker(Path script) throws Exception {
    Process process =
        new ProcessBuilder(
                "docker",
                "run",
                "--rm",
                "--cap-add",
                "NET_ADMIN",
                "--cap-add",
                "NET_RAW",
                "--entrypoint",
                "bash",
                "-v",
                script + ":/ipvs.sh:ro",
                "-v",
                "/usr/sbin/ip:/usr/sbin/ip:ro",
                "-v",
                "/usr/bin/nc:/usr/bin/nc:ro",
                "-v",
                "/usr/sbin/ipvsadm:/usr/sbin/ipvsadm:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libbpf.so.1:/lib/x86_64-linux-gnu/libbpf.so.1:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libbsd.so.0:/lib/x86_64-linux-gnu/libbsd.so.0:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libcap.so.2:/lib/x86_64-linux-gnu/libcap.so.2:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libelf.so.1:/lib/x86_64-linux-gnu/libelf.so.1:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libmd.so.0:/lib/x86_64-linux-gnu/libmd.so.0:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libmnl.so.0:/lib/x86_64-linux-gnu/libmnl.so.0:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libnl-3.so.200:/lib/x86_64-linux-gnu/libnl-3.so.200:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libnl-genl-3.so.200:/lib/x86_64-linux-gnu/libnl-genl-3.so.200:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libpopt.so.0:/lib/x86_64-linux-gnu/libpopt.so.0:ro",
                "-v",
                "/lib/x86_64-linux-gnu/libzstd.so.1:/lib/x86_64-linux-gnu/libzstd.so.1:ro",
                "postgres:18",
                "/ipvs.sh")
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes());
    int code = process.waitFor();
    if (code != 0) {
      throw new AssertionError(output);
    }
    return code;
  }
}
