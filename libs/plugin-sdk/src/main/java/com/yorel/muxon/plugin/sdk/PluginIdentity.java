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

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;

/**
 * A certificate with its key, and the certificate of the authority that issued it. The private key
 * is not part of {@link #toString}.
 */
public record PluginIdentity(
    X509Certificate certificate, PrivateKey privateKey, X509Certificate authority) {

  public static PluginIdentity fromPem(String certificate, String privateKey, String authority) {
    return new PluginIdentity(
        PluginCertificates.certificate(certificate),
        PluginCertificates.privateKey(privateKey),
        PluginCertificates.certificate(authority));
  }

  public String name() {
    return PluginCertificates.nameIn(certificate);
  }

  /** Whether the private key belongs to the certificate. */
  public boolean keyFits() {
    try {
      byte[] text = {1};
      Signature signature = Signature.getInstance("SHA256withECDSA");
      signature.initSign(privateKey);
      signature.update(text);
      byte[] signed = signature.sign();
      signature.initVerify(certificate.getPublicKey());
      signature.update(text);
      return signature.verify(signed);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  @Override
  public String toString() {
    return "PluginIdentity[" + name() + ", until " + certificate.getNotAfter().toInstant() + "]";
  }
}
