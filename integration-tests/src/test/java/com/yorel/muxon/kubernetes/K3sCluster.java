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
package com.yorel.muxon.kubernetes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * A Kubernetes cluster (k3s) in a container, for tests that install the Helm chart. It uses the
 * images of the local Docker and downloads none. The test machine must reach the container by its
 * address, as on Linux.
 */
final class K3sCluster implements AutoCloseable {

  private static final String VERSION = "v1.34.1-k3s1";

  /** What k3s itself needs. They belong to the version above. */
  private static final List<String> OWN_IMAGES =
      List.of(
          "rancher/mirrored-pause:3.6",
          "rancher/mirrored-coredns-coredns:1.12.3",
          "rancher/local-path-provisioner:v0.0.32",
          "rancher/mirrored-library-busybox:1.36.1",
          "rancher/klipper-lb:v0.4.13");

  private final Path directory;
  private final GenericContainer<?> container;

  K3sCluster(Path directory, List<String> images) throws Exception {
    this.directory = directory;
    for (String image : OWN_IMAGES) {
      if (run(Duration.ofMinutes(1), false, "docker", "image", "inspect", image) == null) {
        run(Duration.ofMinutes(5), true, "docker", "pull", "--quiet", image);
      }
    }
    List<String> all = new ArrayList<>(OWN_IMAGES);
    all.addAll(images);
    // k3s imports every archive in this directory when it starts.
    Path archive = directory.resolve("images.tar");
    List<String> save = new ArrayList<>(List.of("docker", "save", "--output", archive.toString()));
    save.addAll(all);
    run(Duration.ofMinutes(5), true, save.toArray(String[]::new));

    container =
        new GenericContainer<>(DockerImageName.parse("rancher/k3s:" + VERSION))
            .withPrivilegedMode(true)
            .withTmpFs(Map.of("/run", "", "/var/run", ""))
            .withCopyFileToContainer(
                MountableFile.forHostPath(archive), "/var/lib/rancher/k3s/agent/images/images.tar")
            .withCopyFileToContainer(
                MountableFile.forClasspathResource("k3s/containerd-config.toml"),
                "/var/lib/rancher/k3s/agent/etc/containerd/config-v3.toml.tmpl")
            .withCommand("server", "--disable=traefik,metrics-server", "--tls-san=127.0.0.1")
            .withExposedPorts(6443)
            .waitingFor(
                Wait.forLogMessage(".*Node controller sync successful.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(4)));
    container.start();
    Files.delete(archive);
    String config = container.execInContainer("cat", "/etc/rancher/k3s/k3s.yaml").getStdout();
    Files.writeString(
        kubeconfig(),
        config.replace(
            "https://127.0.0.1:6443", "https://127.0.0.1:" + container.getMappedPort(6443)));
  }

  /** The address of the cluster's only server, where services of the type LoadBalancer answer. */
  String address() {
    return network().getIpAddress();
  }

  /** The test machine, as the pods see it. */
  String testMachine() {
    return network().getGateway();
  }

  private com.github.dockerjava.api.model.ContainerNetwork network() {
    return container
        .getContainerInfo()
        .getNetworkSettings()
        .getNetworks()
        .values()
        .iterator()
        .next();
  }

  String kubectl(String... arguments) throws Exception {
    List<String> command = new ArrayList<>(List.of("kubectl"));
    command.addAll(List.of(arguments));
    var result = container.execInContainer(command.toArray(String[]::new));
    if (result.getExitCode() != 0) {
      throw new IllegalStateException(String.join(" ", command) + ": " + result.getStderr());
    }
    return result.getStdout();
  }

  /** Runs the helm of this machine, or the one that MUXON_ITS_HELM names. */
  String helm(String... arguments) throws Exception {
    List<String> command =
        new ArrayList<>(List.of(System.getenv().getOrDefault("MUXON_ITS_HELM", "helm")));
    command.addAll(List.of(arguments));
    command.addAll(List.of("--kubeconfig", kubeconfig().toString()));
    return run(Duration.ofMinutes(12), true, command.toArray(String[]::new));
  }

  private Path kubeconfig() {
    return directory.resolve("kubeconfig.yaml");
  }

  /** Returns the output, or null if the command failed and may fail. */
  static String run(Duration timeout, boolean mustSucceed, String... command) throws Exception {
    Path output = Files.createTempFile("k3s-", ".log");
    try {
      ProcessBuilder builder =
          new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
      // The cluster is on this machine.
      builder.environment().merge("NO_PROXY", "127.0.0.1", (old, own) -> old + "," + own);
      Process process = builder.start();
      if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException("No end after " + timeout + ": " + List.of(command));
      }
      String text = Files.readString(output);
      if (process.exitValue() == 0) {
        return text;
      }
      if (mustSucceed) {
        throw new IllegalStateException(List.of(command) + " failed: " + text);
      }
      return null;
    } catch (IOException e) {
      throw new IllegalStateException(command[0] + " is needed for this test", e);
    } finally {
      Files.deleteIfExists(output);
    }
  }

  @Override
  public void close() {
    container.stop();
  }
}
