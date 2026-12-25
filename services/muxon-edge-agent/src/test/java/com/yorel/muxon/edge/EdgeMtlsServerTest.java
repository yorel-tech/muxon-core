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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.EdgeDesiredState;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** mTLS listener: a generated certificate can call health; an untrusted identity cannot apply. */
class EdgeMtlsServerTest {

  @TempDir java.nio.file.Path temp;

  @Test
  void trustedCertificatePassesHealthAndUntrustedIdentityChangesNothing() throws Exception {
    TestCertificates certs = TestCertificates.generate(temp);
    RecordingRunner runner = new RecordingRunner();
    EdgeAgentService service = EdgeAgentMain.serviceFor(Set.of("edge-trusted"), runner);
    try (EdgeMtlsServer server =
        EdgeMtlsServer.start(
            0,
            EdgeTls.keyManager(certs.serverKeystore, certs.password),
            EdgeTls.trustManager(certs.serverTrust, certs.password),
            service)) {
      try (EdgeAgentClient trusted =
          new EdgeAgentClient(
              "127.0.0.1",
              server.port(),
              EdgeTls.keyManager(certs.trustedClient, certs.password),
              EdgeTls.trustManager(certs.clientTrust, certs.password))) {
        assertEquals("SERVING", trusted.health());
        String json = EdgeJson.stateJson(state());
        assertTrue(trusted.validate(json));
        assertTrue(trusted.apply(json).contains("\"changed\":true"));
        assertEquals(List.of(), EdgeJson.tunnels(trusted.observeTunnels()));
      }
      try (EdgeAgentClient intruder =
          new EdgeAgentClient(
              "127.0.0.1",
              server.port(),
              EdgeTls.keyManager(certs.untrustedClient, certs.password),
              EdgeTls.trustManager(certs.clientTrust, certs.password))) {
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, intruder::health);
        assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode());
      }
      try (EdgeAgentClient sameCaWrongName =
          new EdgeAgentClient(
              "127.0.0.1",
              server.port(),
              EdgeTls.keyManager(certs.strangerClient, certs.password),
              EdgeTls.trustManager(certs.clientTrust, certs.password))) {
        StatusRuntimeException error =
            assertThrows(
                StatusRuntimeException.class,
                () -> sameCaWrongName.apply(EdgeJson.stateJson(state())));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
      }
    }
  }

  private static EdgeDesiredState state() {
    return new EdgeDesiredState(
            UUID.fromString("11111111-1111-1111-1111-111111111111"),
            UUID.fromString("22222222-2222-2222-2222-222222222222"),
            1,
            null,
            List.of(
                new EdgeDesiredState.EdgeSubnetAttachment(
                    UUID.fromString("33333333-3333-3333-3333-333333333333"),
                    "10.20.0.0/24",
                    "10.20.0.1",
                    null)),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of())
        .withDigest();
  }

  private static final class RecordingRunner implements CommandRunner {
    @Override
    public Result run(java.util.List<String> argv, String stdin) {
      return new Result(0, "", "");
    }
  }
}
