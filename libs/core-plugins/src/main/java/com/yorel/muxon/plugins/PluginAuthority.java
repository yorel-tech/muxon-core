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
package com.yorel.muxon.plugins;

import com.yorel.muxon.common.EncryptionUtil;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugin.sdk.PluginIdentity;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCSException;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;
import org.springframework.jdbc.core.JdbcOperations;

/**
 * Issues the certificates with which Muxon and its plugins recognise each other. Its key is in the
 * database, encrypted, and is made when it is first needed.
 *
 * <p>A certificate belongs to the name of a plugin, so all versions and copies can have one. The
 * serial number starts with the time of issue by the clock of the database, and a reset makes
 * everything before it invalid.
 */
public class PluginAuthority {

  static final Duration PLUGIN_VALIDITY = Duration.ofDays(365);
  private static final Duration LONG_VALIDITY = Duration.ofDays(3650);

  /** The clock of a plugin may be a little behind. */
  private static final Duration CLOCK_DIFFERENCE = Duration.ofHours(1);

  private static final SecureRandom RANDOM = new SecureRandom();

  private record Authority(X509Certificate certificate, PrivateKey key) {}

  private final JdbcOperations db;
  private volatile Authority authority;

  public PluginAuthority(JdbcOperations db) {
    this.db = db;
  }

  public X509Certificate certificate() {
    return authority().certificate();
  }

  private Authority authority() {
    Authority known = authority;
    if (known == null) {
      known = stored();
      if (known == null) {
        create();
        known = stored();
      }
      authority = known;
    }
    return known;
  }

  private Authority stored() {
    List<Authority> rows =
        db.query(
            "SELECT certificate, private_key FROM plugin_authority",
            (row, i) ->
                new Authority(
                    PluginCertificates.certificate(row.getString(1)),
                    PluginCertificates.privateKey(EncryptionUtil.decrypt(row.getString(2)))));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private void create() {
    KeyPair key = PluginCertificates.newKey();
    X500Principal name = new X500Principal("CN=Muxon plugins");
    X509Certificate certificate =
        sign(name, key.getPrivate(), name, key.getPublic(), LONG_VALIDITY, null, now());
    // Another copy may do the same at this moment. The first one counts.
    db.update(
        "INSERT INTO plugin_authority (id, certificate, private_key) VALUES (1, ?, ?)"
            + " ON CONFLICT DO NOTHING",
        PluginCertificates.pem(certificate),
        EncryptionUtil.encrypt(PluginCertificates.pem(key.getPrivate())));
  }

  /** What Muxon shows to plugins. It is made anew at each start and stored nowhere. */
  public PluginIdentity muxon() {
    KeyPair key = PluginCertificates.newKey();
    return new PluginIdentity(
        issue(PluginCertificates.MUXON, key.getPublic(), LONG_VALIDITY),
        key.getPrivate(),
        certificate());
  }

  /** A certificate with a new key, for handing over to whoever runs the plugin. */
  public PluginIdentity issue(String plugin) {
    KeyPair key = PluginCertificates.newKey();
    return new PluginIdentity(
        issueForPlugin(plugin, key.getPublic()), key.getPrivate(), certificate());
  }

  /**
   * @param request PKCS#10. Its name is ignored, and its signature proves that the plugin has the
   *     key.
   */
  public X509Certificate renew(String plugin, byte[] request) {
    PublicKey key;
    try {
      JcaPKCS10CertificationRequest parsed = new JcaPKCS10CertificationRequest(request);
      key = parsed.getPublicKey();
      if (!parsed.isSignatureValid(new JcaContentVerifierProviderBuilder().build(key))) {
        throw new IllegalArgumentException("The signature of the certificate request is wrong");
      }
    } catch (IOException | GeneralSecurityException | OperatorCreationException | PKCSException e) {
      throw new IllegalArgumentException("Not a certificate request", e);
    }
    return issueForPlugin(plugin, key);
  }

  private X509Certificate issueForPlugin(String plugin, PublicKey key) {
    X509Certificate certificate = issue(plugin, key, PLUGIN_VALIDITY);
    db.update(
        "INSERT INTO plugin_certificates (plugin_name, newest_ends_at) VALUES (?, ?)"
            + " ON CONFLICT (plugin_name) DO UPDATE SET newest_ends_at = EXCLUDED.newest_ends_at",
        plugin,
        Timestamp.from(certificate.getNotAfter().toInstant()));
    return certificate;
  }

  private X509Certificate issue(String name, PublicKey key, Duration validity) {
    Authority by = authority();
    return sign(
        by.certificate().getSubjectX500Principal(),
        by.key(),
        new X500Principal("CN=" + name),
        key,
        validity,
        PluginCertificates.hostOf(name),
        now());
  }

  /** Makes every certificate of a plugin from before this moment invalid. */
  public void reset(String plugin) {
    db.update(
        "INSERT INTO plugin_certificates (plugin_name, valid_from_ms) VALUES (?, ?)"
            + " ON CONFLICT (plugin_name) DO UPDATE SET valid_from_ms = EXCLUDED.valid_from_ms",
        plugin,
        now());
  }

  /** The time of the last reset, or 0. */
  public long validFrom(String plugin) {
    List<Long> rows =
        db.queryForList(
            "SELECT valid_from_ms FROM plugin_certificates WHERE plugin_name = ?",
            Long.class,
            plugin);
    return rows.isEmpty() ? 0 : rows.getFirst();
  }

  /** Milliseconds since 1970 at which a certificate was issued. */
  public static long issuedAt(X509Certificate certificate) {
    return certificate.getSerialNumber().shiftRight(64).longValue();
  }

  private long now() {
    return db.queryForObject(
        "SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint", Long.class);
  }

  private static X509Certificate sign(
      X500Principal issuer,
      PrivateKey issuerKey,
      X500Principal subject,
      PublicKey key,
      Duration validity,
      String host,
      long now) {
    BigInteger serial = BigInteger.valueOf(now).shiftLeft(64).or(new BigInteger(64, RANDOM));
    Instant start = Instant.ofEpochMilli(now);
    JcaX509v3CertificateBuilder builder =
        new JcaX509v3CertificateBuilder(
            issuer,
            serial,
            Date.from(start.minus(CLOCK_DIFFERENCE)),
            Date.from(start.plus(validity)),
            subject,
            key);
    try {
      boolean isAuthority = host == null;
      if (isAuthority) {
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign));
      } else {
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            new ExtendedKeyUsage(
                new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            new GeneralNames(new GeneralName(GeneralName.dNSName, host)));
      }
      return new JcaX509CertificateConverter()
          .getCertificate(
              builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey)));
    } catch (IOException | GeneralSecurityException | OperatorCreationException e) {
      throw new IllegalStateException("The certificate cannot be signed", e);
    }
  }
}
