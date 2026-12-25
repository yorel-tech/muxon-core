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

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process entrypoint. Listens with mTLS and blocks until the process is signalled.
 *
 * <p>Arguments: {@code --port}, {@code --keystore}, {@code --truststore}, {@code --bind}, {@code
 * --state-dir}, and one or more {@code --identity} common names. The password of both stores comes
 * from the environment variable {@value #PASSWORD_VARIABLE}, because every local user can read the
 * arguments of a process.
 */
public final class EdgeAgentMain {

  private static final Logger logger = LoggerFactory.getLogger(EdgeAgentMain.class);

  static final String PASSWORD_VARIABLE = "EDGE_STORE_PASS";

  private EdgeAgentMain() {}

  public static void main(String[] args) throws Exception {
    int port = 7443;
    Path keystore = null;
    Path truststore = null;
    String bind = "0.0.0.0";
    Path stateDir = null;
    java.util.LinkedHashSet<String> identities = new java.util.LinkedHashSet<>();
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--port" -> port = Integer.parseInt(args[++i]);
        case "--bind" -> bind = args[++i];
        case "--state-dir" -> stateDir = Path.of(args[++i]);
        case "--keystore" -> keystore = Path.of(args[++i]);
        case "--truststore" -> truststore = Path.of(args[++i]);
        case "--identity" -> identities.add(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (keystore == null || truststore == null || identities.isEmpty()) {
      throw new IllegalArgumentException(
          "usage: --keystore --truststore --identity [--port] [--bind] [--state-dir]");
    }
    char[] password = storePassword(System.getenv());
    CommandRunner runner = CommandRunner.process();
    EdgeAgentService service =
        new EdgeAgentService(
            new EdgeIdentityGate(identities),
            new GenerationStore(stateDir == null ? null : stateDir.resolve("generations.json")),
            new NftablesApplicator(runner),
            new DataplaneApplicator(runner),
            new EdgeLinks(runner),
            new VpnApplicator(runner, stateDir));
    try {
      service.restore();
    } catch (EdgeAgentException e) {
      // The control plane sends the state again; until then the listener must be up.
      logger.error("Could not reinstall the saved network state: {}", e.getMessage());
    }
    EdgeMtlsServer server =
        EdgeMtlsServer.start(
            new InetSocketAddress(bind, port),
            EdgeTls.keyManager(keystore, password),
            EdgeTls.trustManager(truststore, password),
            service);
    logger.info("muxon edge agent listening on {}:{}", bind, server.port());
    Thread.currentThread().join();
  }

  static char[] storePassword(Map<String, String> environment) {
    String password = environment.get(PASSWORD_VARIABLE);
    if (password == null || password.isEmpty()) {
      throw new IllegalArgumentException(
          "set " + PASSWORD_VARIABLE + " to the password of the keystore and the truststore");
    }
    return password.toCharArray();
  }

  /** Visible for the packaging smoke test. */
  public static EdgeAgentService serviceFor(Set<String> identities, CommandRunner runner) {
    return new EdgeAgentService(
        new EdgeIdentityGate(identities),
        new GenerationStore(),
        new NftablesApplicator(runner),
        new DataplaneApplicator(runner),
        new EdgeLinks(runner),
        new VpnApplicator(runner, null));
  }
}
