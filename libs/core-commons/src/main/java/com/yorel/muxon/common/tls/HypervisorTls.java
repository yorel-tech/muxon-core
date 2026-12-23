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
package com.yorel.muxon.common.tls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * How Muxon decides whether to trust a hypervisor's TLS certificate.
 *
 * <p>The choice is stored with the provider credentials, under these keys:
 *
 * <ul>
 *   <li>{@value #FINGERPRINT_KEY}: accept exactly the server certificate with this SHA-256
 *       fingerprint. This is the usual choice for a self-signed server.
 *   <li>{@value #CA_CERTIFICATE_KEY}: accept certificates issued by this PEM CA, for the host that
 *       was asked for.
 *   <li>{@value #VERIFY_KEY}{@code =false}: accept any certificate. Lab use only.
 * </ul>
 *
 * <p>With none of them set, the certificate must be valid for the host and issued by a CA that the
 * Java runtime trusts.
 */
public final class HypervisorTls {

  public static final String FINGERPRINT_KEY = "tlsFingerprint";
  public static final String CA_CERTIFICATE_KEY = "tlsCaCertificate";
  public static final String VERIFY_KEY = "tlsVerify";

  /** Which rule applies to a connection. */
  public enum Mode {
    SYSTEM,
    CA,
    FINGERPRINT,
    INSECURE
  }

  private static final HexFormat COLON_HEX = HexFormat.ofDelimiter(":").withUpperCase();
  private static final int SHA256_HEX_LENGTH = 64;

  private final Mode mode;
  private final SSLContext sslContext;

  private HypervisorTls(Mode mode, X509ExtendedTrustManager trustManager) {
    this.mode = mode;
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trustManager}, null);
      this.sslContext = context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to initialize TLS", e);
    }
  }

  /** Reads the trust settings from a provider's credential map. A null map means defaults. */
  public static HypervisorTls fromCredentials(Map<String, String> credentials) {
    Mode mode = modeOf(credentials);
    return switch (mode) {
      case INSECURE -> insecure();
      case FINGERPRINT ->
          new HypervisorTls(
              mode, new PinnedTrustManager(normalizeFingerprint(credentials.get(FINGERPRINT_KEY))));
      case CA ->
          new HypervisorTls(
              mode,
              new ReportingTrustManager(caTrustManager(credentials.get(CA_CERTIFICATE_KEY)), true));
      case SYSTEM -> new HypervisorTls(mode, new ReportingTrustManager(trustManager(null), true));
    };
  }

  /** Accepts any certificate. Only for an explicit operator opt-out. */
  public static HypervisorTls insecure() {
    return new HypervisorTls(Mode.INSECURE, new ReportingTrustManager(null, false));
  }

  /** The rule a credential map selects, without parsing certificates. */
  public static Mode modeOf(Map<String, String> credentials) {
    if (credentials == null) {
      return Mode.SYSTEM;
    }
    if ("false".equalsIgnoreCase(trimToEmpty(credentials.get(VERIFY_KEY)))) {
      return Mode.INSECURE;
    }
    if (!trimToEmpty(credentials.get(FINGERPRINT_KEY)).isEmpty()) {
      return Mode.FINGERPRINT;
    }
    if (!trimToEmpty(credentials.get(CA_CERTIFICATE_KEY)).isEmpty()) {
      return Mode.CA;
    }
    return Mode.SYSTEM;
  }

  /**
   * Checks that the trust settings can be used.
   *
   * @throws IllegalArgumentException if the fingerprint, CA certificate or verify flag is malformed
   */
  public static void validate(Map<String, String> credentials) {
    if (credentials == null) {
      return;
    }
    String verify = trimToEmpty(credentials.get(VERIFY_KEY)).toLowerCase(Locale.ROOT);
    if (!verify.isEmpty() && !verify.equals("true") && !verify.equals("false")) {
      throw new IllegalArgumentException(VERIFY_KEY + " must be true or false");
    }
    if (!trimToEmpty(credentials.get(FINGERPRINT_KEY)).isEmpty()) {
      normalizeFingerprint(credentials.get(FINGERPRINT_KEY));
    }
    if (!trimToEmpty(credentials.get(CA_CERTIFICATE_KEY)).isEmpty()) {
      caTrustManager(credentials.get(CA_CERTIFICATE_KEY));
    }
  }

  /** Whether a credential key is a TLS setting rather than a secret. */
  public static boolean isSetting(String key) {
    return FINGERPRINT_KEY.equals(key) || CA_CERTIFICATE_KEY.equals(key) || VERIFY_KEY.equals(key);
  }

  public Mode mode() {
    return mode;
  }

  public SSLContext sslContext() {
    return sslContext;
  }

  /** SHA-256 fingerprint in the form Proxmox shows it: upper-case hex pairs joined by colons. */
  public static String fingerprint(X509Certificate certificate) throws CertificateException {
    try {
      return COLON_HEX.formatHex(
          MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      throw new CertificateException("Unable to fingerprint certificate", e);
    }
  }

  private static String normalizeFingerprint(String value) {
    String hex = value.replaceAll("[:\\s]", "");
    if (hex.length() != SHA256_HEX_LENGTH || !hex.chars().allMatch(HexFormat::isHexDigit)) {
      throw new IllegalArgumentException(
          FINGERPRINT_KEY + " must be a SHA-256 fingerprint (32 hex pairs)");
    }
    return COLON_HEX.formatHex(HexFormat.of().parseHex(hex));
  }

  private static X509ExtendedTrustManager caTrustManager(String pem) {
    try {
      Collection<? extends Certificate> certificates =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(
                  new ByteArrayInputStream(pem.trim().getBytes(StandardCharsets.UTF_8)));
      if (certificates.isEmpty()) {
        throw new CertificateException("no certificate found");
      }
      KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
      store.load(null, null);
      int index = 0;
      for (Certificate certificate : certificates) {
        store.setCertificateEntry("ca-" + index++, certificate);
      }
      return trustManager(store);
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalArgumentException(
          CA_CERTIFICATE_KEY + " must be a PEM certificate: " + e.getMessage(), e);
    }
  }

  /** A null store selects the CAs that the Java runtime trusts. */
  private static X509ExtendedTrustManager trustManager(KeyStore store) {
    try {
      TrustManagerFactory factory =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init(store);
      for (TrustManager candidate : factory.getTrustManagers()) {
        if (candidate instanceof X509ExtendedTrustManager extended) {
          return extended;
        }
      }
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to initialize TLS trust", e);
    }
    throw new IllegalStateException("No X.509 trust manager available");
  }

  private static String trimToEmpty(String value) {
    return value == null ? "" : value.trim();
  }

  private static CertificateException untrusted(X509Certificate[] chain, String reason)
      throws CertificateException {
    return new CertificateException(
        "The server's certificate is not trusted ("
            + reason
            + "). SHA-256 fingerprint: "
            + fingerprint(chain[0]));
  }

  private static String reason(CertificateException e) {
    String message = String.valueOf(e.getMessage());
    return message.contains("PKIX path building failed") ? "its issuer is unknown" : message;
  }

  /** Client certificates are never checked: Muxon is always the TLS client here. */
  private abstract static class ServerTrustManager extends X509ExtendedTrustManager {

    @Override
    public final void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      throw new CertificateException("Client certificates are not accepted");
    }

    @Override
    public final void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      checkClientTrusted(chain, authType);
    }

    @Override
    public final void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      checkClientTrusted(chain, authType);
    }

    @Override
    public final X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }

  /**
   * Accepts one certificate. The fingerprint identifies the server on its own, so the host name in
   * the certificate is not compared.
   */
  private static final class PinnedTrustManager extends ServerTrustManager {
    private final String expected;

    PinnedTrustManager(String expected) {
      this.expected = expected;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      if (!expected.equals(fingerprint(chain[0]))) {
        throw untrusted(chain, "it does not match the saved fingerprint");
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      checkServerTrusted(chain, authType);
    }
  }

  /** Normal PKIX and host checks, adding the presented fingerprint to a failure. */
  private static final class ReportingTrustManager extends ServerTrustManager {
    private final X509ExtendedTrustManager delegate;
    private final boolean verify;

    ReportingTrustManager(X509ExtendedTrustManager delegate, boolean verify) {
      this.delegate = delegate;
      this.verify = verify;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      check(chain, () -> delegate.checkServerTrusted(chain, authType));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      check(chain, () -> delegate.checkServerTrusted(chain, authType, socket));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      check(chain, () -> delegate.checkServerTrusted(chain, authType, engine));
    }

    private void check(X509Certificate[] chain, Check check) throws CertificateException {
      if (!verify) {
        return;
      }
      try {
        check.run();
      } catch (CertificateException e) {
        CertificateException reported = untrusted(chain, reason(e));
        reported.initCause(e);
        throw reported;
      }
    }

    private interface Check {
      void run() throws CertificateException;
    }
  }
}
