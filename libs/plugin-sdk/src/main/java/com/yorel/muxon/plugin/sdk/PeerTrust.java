/*
 * Copyright 2027 Yorel.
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
package com.yorel.muxon.plugin.sdk;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.function.Predicate;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Accepts a certificate that the authority issued, that has not ended, and that passes a check of
 * its own. Names are in the certificate, so the address of the peer does not matter.
 */
public final class PeerTrust extends X509ExtendedTrustManager {

  private final X509Certificate authority;
  private final Predicate<X509Certificate> check;

  public PeerTrust(X509Certificate authority, Predicate<X509Certificate> check) {
    this.authority = authority;
    this.check = check;
  }

  /** Accepts only Muxon. Another plugin has a certificate of the same authority. */
  public static PeerTrust muxon(X509Certificate authority) {
    return new PeerTrust(
        authority, c -> PluginCertificates.MUXON.equals(PluginCertificates.nameIn(c)));
  }

  private void check(X509Certificate[] chain) throws CertificateException {
    if (chain == null || chain.length == 0) {
      throw new CertificateException("No certificate");
    }
    X509Certificate peer = chain[0];
    peer.checkValidity();
    authority.checkValidity();
    try {
      peer.verify(authority.getPublicKey());
    } catch (GeneralSecurityException e) {
      throw new CertificateException("The certificate is not from this Muxon", e);
    }
    // The authority signs only end certificates, and is itself not one.
    if (peer.getBasicConstraints() != -1) {
      throw new CertificateException("An authority is not a peer");
    }
    boolean accepted;
    try {
      accepted = check.test(peer);
    } catch (IllegalArgumentException e) {
      throw new CertificateException(e.getMessage(), e);
    }
    if (!accepted) {
      throw new CertificateException(
          "The certificate of " + peer.getSubjectX500Principal() + " is not accepted here");
    }
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
    check(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
    check(chain);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine)
      throws CertificateException {
    check(chain);
  }

  @Override
  public X509Certificate[] getAcceptedIssuers() {
    return new X509Certificate[] {authority};
  }
}
