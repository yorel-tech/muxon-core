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
package com.yorel.muxon.services.plugin;

import com.google.protobuf.ByteString;
import com.yorel.muxon.grpc.plugin.v1.GetInstallationRequest;
import com.yorel.muxon.grpc.plugin.v1.Installation;
import com.yorel.muxon.grpc.plugin.v1.PluginHostServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateRequest;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateResponse;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugins.PluginAuthority;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** What every active plugin may ask. */
@Component
class PluginHostInfo extends PluginHostServiceGrpc.PluginHostServiceImplBase
    implements PluginHostModule {

  private final PluginAuthority authority;
  private final ObjectProvider<PluginLicense> license;
  private final String edition;
  private final String version;

  PluginHostInfo(
      PluginAuthority authority,
      ObjectProvider<PluginLicense> license,
      @Value("${muxon.edition:CORE}") String edition,
      @Value("${muxon.version:unknown}") String version) {
    this.authority = authority;
    this.license = license;
    this.edition = edition.toLowerCase(Locale.ROOT);
    this.version = version;
  }

  @Override
  public String capability() {
    return null;
  }

  @Override
  public void getInstallation(GetInstallationRequest request, StreamObserver<Installation> answer) {
    PluginLicense enterprise = license.getIfAvailable();
    answer.onNext(
        Installation.newBuilder()
            .setEdition(edition)
            .setVersion(version)
            .setEnterpriseReadOnly(enterprise != null && enterprise.isReadOnly())
            .addAllAcceptedCapabilities(
                PluginCaller.current().accepted().stream().sorted().toList())
            .build());
    answer.onCompleted();
  }

  @Override
  public void renewCertificate(
      RenewCertificateRequest request, StreamObserver<RenewCertificateResponse> answer) {
    ByteString signingRequest = request.getCertificateRequest();
    RenewCertificateResponse renewed;
    try {
      renewed =
          RenewCertificateResponse.newBuilder()
              .setCertificate(
                  PluginCertificates.pem(
                      authority.renew(PluginCaller.current().name(), signingRequest.toByteArray())))
              .setCaCertificate(PluginCertificates.pem(authority.certificate()))
              .build();
    } catch (IllegalArgumentException e) {
      answer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
      return;
    }
    answer.onNext(renewed);
    answer.onCompleted();
  }
}
