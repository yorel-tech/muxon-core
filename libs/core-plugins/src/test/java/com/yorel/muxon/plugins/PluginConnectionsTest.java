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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import com.yorel.muxon.grpc.plugin.v1.ApiRequest;
import com.yorel.muxon.grpc.plugin.v1.ApiResponse;
import com.yorel.muxon.grpc.plugin.v1.CheckRequest;
import com.yorel.muxon.grpc.plugin.v1.CheckResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginApiServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginCheckServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.PluginHostServiceGrpc;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateRequest;
import com.yorel.muxon.grpc.plugin.v1.RenewCertificateResponse;
import com.yorel.muxon.plugin.sdk.FolderIdentityStore;
import com.yorel.muxon.plugin.sdk.IdentityStore;
import com.yorel.muxon.plugin.sdk.MuxonPlugin;
import com.yorel.muxon.plugin.sdk.PeerTrust;
import com.yorel.muxon.plugin.sdk.PluginApi;
import com.yorel.muxon.plugin.sdk.PluginCertificates;
import com.yorel.muxon.plugin.sdk.PluginChecks;
import com.yorel.muxon.plugin.sdk.PluginIdentity;
import com.yorel.muxon.plugins.PluginConnections.Context;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginConnections.Target;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Muxon and plugins over real connections. Only the database is not real. */
class PluginConnectionsTest {

  private static final Duration SOON = Duration.ofSeconds(5);
  private static final Duration SHORT = Duration.ofMillis(200);

  private final FakeAuthorityDatabase database = new FakeAuthorityDatabase();
  private final PluginAuthority authority = new PluginAuthority(database.db);
  private final PluginConnections muxon =
      new PluginConnections(authority, 5, Duration.ofMinutes(5));
  private final List<AutoCloseable> running = new ArrayList<>();

  private volatile Duration apiDelay = Duration.ZERO;

  @AfterEach
  void stop() throws Exception {
    muxon.close();
    for (AutoCloseable each : running) {
      each.close();
    }
  }

  /** Keeps one identity in memory. */
  private static final class MemoryStore implements IdentityStore {
    private PluginIdentity identity;

    MemoryStore(PluginIdentity identity) {
      this.identity = identity;
    }

    @Override
    public Optional<PluginIdentity> load() {
      return Optional.ofNullable(identity);
    }

    @Override
    public void save(PluginIdentity next) {
      identity = next;
    }
  }

  private MuxonPlugin plugin(IdentityStore certificate, IdentityStore store, String muxonAddress)
      throws IOException {
    MuxonPlugin plugin =
        MuxonPlugin.named("report", "1.0.0")
            .port(0)
            .muxon(muxonAddress)
            .firstCertificate(certificate)
            .store(store)
            .service(
                new PluginApi()
                    .on(
                        "SYSTEM",
                        "GET",
                        "/echo",
                        request -> {
                          try {
                            Thread.sleep(apiDelay);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                          return PluginApi.json(200, "{}");
                        }))
            .service(new PluginChecks().on("VM_CREATE", request -> PluginChecks.allow()))
            .start();
    running.add(plugin);
    return plugin;
  }

  private MuxonPlugin plugin() throws IOException {
    return plugin(new MemoryStore(authority.issue("report")), null, null);
  }

  private static Target at(MuxonPlugin plugin) {
    return new Target(UUID.randomUUID(), "report", "localhost:" + plugin.port());
  }

  private ApiResponse callApi(Target target, Duration limit) {
    return muxon.call(
        target,
        Kind.API,
        limit,
        Context.NONE,
        (channel, deadline) ->
            PluginApiServiceGrpc.newBlockingStub(channel)
                .withDeadline(deadline)
                .handle(ApiRequest.newBuilder().setMethod("GET").setRoute("/echo").build()));
  }

  private CheckResponse callCheck(Target target) {
    return muxon.call(
        target,
        Kind.CHECK,
        SOON,
        Context.NONE,
        (channel, deadline) ->
            PluginCheckServiceGrpc.newBlockingStub(channel)
                .withDeadline(deadline)
                .check(CheckRequest.newBuilder().setKind("VM_CREATE").build()));
  }

  private PluginUnavailableException unavailable(Target target) {
    return assertThrows(PluginUnavailableException.class, () -> callApi(target, SOON));
  }

  @Test
  void bothSidesProveWhoTheyAre() throws Exception {
    assertEquals(200, callApi(at(plugin()), SOON).getStatus());
  }

  @Test
  void anotherProgramAtTheAddressGetsNoRequest() throws Exception {
    // It has a certificate, but of another Muxon.
    PluginAuthority other = new PluginAuthority(new FakeAuthorityDatabase().db);
    MuxonPlugin stranger = plugin(new MemoryStore(other.issue("report")), null, null);

    assertFalse(unavailable(at(stranger)).answered());
  }

  @Test
  void anotherPluginOfThisMuxonAtTheAddressGetsNoRequest() throws Exception {
    MuxonPlugin plugin = plugin();

    unavailable(new Target(UUID.randomUUID(), "billing", "localhost:" + plugin.port()));
  }

  @Test
  void aPluginAnswersOnlyMuxon() throws Exception {
    MuxonPlugin plugin = plugin();
    PluginIdentity billing = authority.issue("billing");
    var channel =
        io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder.forTarget(
                "localhost:" + plugin.port())
            .sslContext(
                PluginCertificates.client(billing, new PeerTrust(billing.authority(), c -> true)))
            .overrideAuthority(PluginCertificates.hostOf("report"))
            .build();
    running.add(channel::shutdownNow);

    assertThrows(
        io.grpc.StatusRuntimeException.class,
        () ->
            PluginApiServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(SOON.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)
                .handle(ApiRequest.getDefaultInstance()));
  }

  @Test
  void aCertificateFromBeforeAResetIsNotAccepted() throws Exception {
    MuxonPlugin plugin = plugin();
    Target target = at(plugin);
    callApi(target, SOON);

    database.clock.set(1000);
    authority.reset("report");
    muxon.reconnect();

    unavailable(target);
    MuxonPlugin again = plugin();
    assertEquals(200, callApi(at(again), SOON).getStatus());
  }

  @Test
  void aCertificateThatHasEndedIsNotAccepted() throws Exception {
    database.clock.set(-Duration.ofDays(366).toMillis());
    PluginIdentity old = authority.issue("report");
    database.clock.set(0);

    unavailable(at(plugin(new MemoryStore(old), null, null)));
  }

  @Test
  void slowReportsDoNotStopChecks() throws Exception {
    Target target = at(plugin());
    apiDelay = Duration.ofSeconds(2);
    for (int i = 0; i < 5; i++) {
      PluginUnavailableException e =
          assertThrows(PluginUnavailableException.class, () -> callApi(target, SHORT));
      assertTrue(e.getMessage().contains("did not answer within 0.2 seconds"), e.getMessage());
    }

    PluginUnavailableException open = unavailable(target);
    assertTrue(open.getMessage().contains("is not called for a while"), open.getMessage());
    callCheck(target);
  }

  @Test
  void anErrorOfThePluginIsNotTheSameAsAPluginThatIsDown() throws Exception {
    Target target = at(plugin());
    PluginUnavailableException e =
        assertThrows(
            PluginUnavailableException.class,
            () ->
                muxon.call(
                    target,
                    Kind.API,
                    SOON,
                    Context.NONE,
                    (channel, deadline) ->
                        PluginApiServiceGrpc.newBlockingStub(channel)
                            .withDeadline(deadline)
                            .handle(ApiRequest.newBuilder().setRoute("/nothing").build())));
    assertTrue(e.answered());

    assertFalse(unavailable(new Target(UUID.randomUUID(), "report", "localhost:1")).answered());
  }

  /** What Muxon serves to plugins, without its checks. */
  private String renewingMuxon() throws IOException {
    Server server =
        NettyServerBuilder.forPort(0)
            .sslContext(
                PluginCertificates.server(
                    muxon.identity(), new PeerTrust(authority.certificate(), c -> true)))
            .addService(
                new PluginHostServiceGrpc.PluginHostServiceImplBase() {
                  @Override
                  public void renewCertificate(
                      RenewCertificateRequest request,
                      StreamObserver<RenewCertificateResponse> answer) {
                    answer.onNext(
                        RenewCertificateResponse.newBuilder()
                            .setCertificate(
                                PluginCertificates.pem(
                                    authority.renew(
                                        "report", request.getCertificateRequest().toByteArray())))
                            .setCaCertificate(PluginCertificates.pem(authority.certificate()))
                            .build());
                    answer.onCompleted();
                  }
                })
            .build()
            .start();
    running.add(server::shutdownNow);
    return "localhost:" + server.getPort();
  }

  @Test
  void aRenewedPluginKeepsItsPortAndTheOtherCopyGoesOn(@TempDir Path folder) throws Exception {
    String address = renewingMuxon();
    PluginIdentity first = authority.issue("report");
    FolderIdentityStore store = new FolderIdentityStore(folder);
    MuxonPlugin one = plugin(new MemoryStore(first), store, address);
    MuxonPlugin two = plugin(new MemoryStore(first), null, address);
    Target target = at(one);
    callApi(target, SOON);
    database.clock.set(10);

    one.renew();

    assertNotEquals(first.certificate(), one.identity().certificate());
    assertEquals(target.address(), "localhost:" + one.port());
    assertEquals(200, callApi(target, SOON).getStatus());
    assertEquals(200, callApi(at(two), SOON).getStatus());
    // After a restart it uses the renewed certificate, although the first one is still there.
    MuxonPlugin restarted = plugin(new MemoryStore(first), store, address);
    assertEquals(one.identity().certificate(), restarted.identity().certificate());
  }

  @Test
  void aNewFirstCertificateAfterAResetWinsOverTheStoredOne() throws Exception {
    PluginIdentity stored = authority.issue("report");
    database.clock.set(1000);
    PluginIdentity given = authority.issue("report");

    MuxonPlugin plugin = plugin(new MemoryStore(given), new MemoryStore(stored), null);

    assertEquals(given.certificate(), plugin.identity().certificate());
  }

  @Test
  void aStoreThatFailsLeavesTheOldCertificateInUse() throws Exception {
    IdentityStore full =
        new IdentityStore() {
          @Override
          public Optional<PluginIdentity> load() {
            return Optional.empty();
          }

          @Override
          public void save(PluginIdentity identity) {
            throw new IllegalStateException("No space left");
          }
        };
    PluginIdentity first = authority.issue("report");
    MuxonPlugin plugin = plugin(new MemoryStore(first), full, renewingMuxon());

    assertThrows(IllegalStateException.class, plugin::renew);

    assertEquals(first, plugin.identity());
    assertEquals(200, callApi(at(plugin), SOON).getStatus());
  }

  @Test
  void aHalfWrittenFolderCountsAsEmpty(@TempDir Path folder) throws Exception {
    FolderIdentityStore store = new FolderIdentityStore(folder);
    store.save(authority.issue("report"));
    assertTrue(store.load().isPresent());

    Files.writeString(
        folder.resolve("tls.key"), PluginCertificates.pem(authority.issue("report").privateKey()));

    assertTrue(store.load().isEmpty());
  }

  @Test
  void aRequestForACertificateMustBeSignedWithItsKey() {
    byte[] request = PluginCertificates.request("billing", PluginCertificates.newKey());

    // The name in the request does not count.
    assertEquals("report", PluginCertificates.nameIn(authority.renew("report", request)));
    request[request.length - 5] ^= 1;
    assertThrows(IllegalArgumentException.class, () -> authority.renew("report", request));
    assertThrows(
        IllegalArgumentException.class,
        () -> authority.renew("report", ByteString.copyFromUtf8("no").toByteArray()));
  }

  @Test
  void twoCopiesOfMuxonShareTheAuthority() {
    PluginAuthority other = new PluginAuthority(database.db);

    assertEquals(authority.certificate(), other.certificate());
    assertArrayEquals(
        authority.certificate().getPublicKey().getEncoded(),
        other.issue("report").authority().getPublicKey().getEncoded());
  }
}
