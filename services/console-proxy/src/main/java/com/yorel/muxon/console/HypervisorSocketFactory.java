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
package com.yorel.muxon.console;

import com.yorel.muxon.common.tls.HypervisorTls;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** Opens TCP or TLS sockets to hypervisor console ports. */
public final class HypervisorSocketFactory {

  private static final int CONNECT_TIMEOUT_MS = 15_000;

  private HypervisorSocketFactory() {}

  /**
   * @param tls certificate rules for a TLS port, or null for a plain TCP port
   */
  public static Socket connect(String host, int port, HypervisorTls tls) throws IOException {
    Socket socket = new Socket();
    try {
      socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
      socket.setTcpNoDelay(true);
      if (tls == null) {
        return socket;
      }
      SSLSocket secured =
          (SSLSocket) tls.sslContext().getSocketFactory().createSocket(socket, host, port, true);
      // Raw sockets do not compare the host name unless asked to.
      SSLParameters parameters = secured.getSSLParameters();
      parameters.setEndpointIdentificationAlgorithm("HTTPS");
      secured.setSSLParameters(parameters);
      secured.startHandshake();
      return secured;
    } catch (IOException e) {
      socket.close();
      throw e;
    }
  }
}
