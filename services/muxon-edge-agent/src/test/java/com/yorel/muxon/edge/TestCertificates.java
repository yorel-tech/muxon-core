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

import java.nio.file.Path;

/** Builds a throwaway CA, server certificate, and two client identities with keytool. */
final class TestCertificates {

  final Path directory;
  final Path serverKeystore;
  final Path serverTrust;
  final Path trustedClient;
  final Path strangerClient;
  final Path untrustedClient;
  final Path clientTrust;
  final char[] password = "changeit".toCharArray();

  private TestCertificates(Path directory) {
    this.directory = directory;
    this.serverKeystore = directory.resolve("server.p12");
    this.serverTrust = directory.resolve("server-trust.p12");
    this.trustedClient = directory.resolve("trusted-client.p12");
    this.strangerClient = directory.resolve("stranger-client.p12");
    this.untrustedClient = directory.resolve("untrusted-client.p12");
    this.clientTrust = directory.resolve("client-trust.p12");
  }

  static TestCertificates generate(Path directory) throws Exception {
    TestCertificates certs = new TestCertificates(directory);
    String keytool = System.getProperty("java.home") + "/bin/keytool";
    Path ca = directory.resolve("ca.p12");
    Path caCert = directory.resolve("ca.crt");
    Path otherCa = directory.resolve("other-ca.p12");
    Path otherCert = directory.resolve("other-ca.crt");
    certs.key(
        keytool,
        "-genkeypair",
        "-alias",
        "ca",
        "-dname",
        "CN=muxon-test-ca",
        "-ext",
        "bc:c",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        ca.toString());
    certs.key(
        keytool,
        "-exportcert",
        "-rfc",
        "-alias",
        "ca",
        "-keystore",
        ca.toString(),
        "-file",
        caCert.toString());
    certs.issue(keytool, ca, "server", "CN=muxon-edge-agent", certs.serverKeystore, caCert, true);
    certs.issue(keytool, ca, "client", "CN=edge-trusted", certs.trustedClient, caCert, false);
    certs.issue(keytool, ca, "client", "CN=edge-stranger", certs.strangerClient, caCert, false);
    certs.key(
        keytool,
        "-genkeypair",
        "-alias",
        "ca",
        "-dname",
        "CN=muxon-other-ca",
        "-ext",
        "bc:c",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        otherCa.toString());
    certs.key(
        keytool,
        "-exportcert",
        "-rfc",
        "-alias",
        "ca",
        "-keystore",
        otherCa.toString(),
        "-file",
        otherCert.toString());
    certs.issue(
        keytool, otherCa, "client", "CN=edge-other", certs.untrustedClient, otherCert, false);
    certs.key(
        keytool,
        "-importcert",
        "-noprompt",
        "-alias",
        "ca",
        "-keystore",
        certs.serverTrust.toString(),
        "-file",
        caCert.toString());
    certs.key(
        keytool,
        "-importcert",
        "-noprompt",
        "-alias",
        "ca",
        "-keystore",
        certs.clientTrust.toString(),
        "-file",
        caCert.toString());
    return certs;
  }

  private void issue(
      String keytool, Path ca, String alias, String dname, Path keystore, Path caCert, boolean san)
      throws Exception {
    key(
        keytool,
        "-genkeypair",
        "-alias",
        alias,
        "-dname",
        dname,
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "2",
        "-storetype",
        "PKCS12",
        "-keystore",
        keystore.toString());
    Path csr = directory.resolve(alias + "-" + keystore.getFileName() + ".csr");
    Path crt = directory.resolve(alias + "-" + keystore.getFileName() + ".crt");
    key(
        keytool,
        "-certreq",
        "-alias",
        alias,
        "-keystore",
        keystore.toString(),
        "-file",
        csr.toString());
    if (san) {
      key(
          keytool,
          "-gencert",
          "-rfc",
          "-alias",
          "ca",
          "-keystore",
          ca.toString(),
          "-infile",
          csr.toString(),
          "-outfile",
          crt.toString(),
          "-ext",
          "san=dns:localhost,ip:127.0.0.1");
    } else {
      key(
          keytool,
          "-gencert",
          "-rfc",
          "-alias",
          "ca",
          "-keystore",
          ca.toString(),
          "-infile",
          csr.toString(),
          "-outfile",
          crt.toString());
    }
    key(
        keytool,
        "-importcert",
        "-noprompt",
        "-alias",
        "ca",
        "-keystore",
        keystore.toString(),
        "-file",
        caCert.toString());
    key(
        keytool,
        "-importcert",
        "-noprompt",
        "-alias",
        alias,
        "-keystore",
        keystore.toString(),
        "-file",
        crt.toString());
  }

  private void key(String keytool, String... args) throws Exception {
    String[] command = new String[args.length + 3];
    command[0] = keytool;
    System.arraycopy(args, 0, command, 1, args.length);
    command[command.length - 2] = "-storepass";
    command[command.length - 1] = new String(password);
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes());
    int code = process.waitFor();
    if (code != 0) {
      throw new IllegalStateException("keytool failed: " + String.join(" ", args) + "\n" + output);
    }
  }
}
