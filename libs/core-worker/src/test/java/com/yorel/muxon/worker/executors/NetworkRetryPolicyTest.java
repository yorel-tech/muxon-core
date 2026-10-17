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
package com.yorel.muxon.worker.executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yorel.muxon.providers.network.NetworkProviderException;
import com.yorel.muxon.providers.network.ProviderErrorCategory;
import com.yorel.muxon.providers.proxmox.ProxmoxApiException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class NetworkRetryPolicyTest {

  @Test
  void taskTimeoutRetriesWithBackoff() {
    NetworkRetryPolicy.Decision first =
        NetworkRetryPolicy.classify(new TimeoutException("slow cluster"), 1);
    assertTrue(first.retryable());
    assertEquals(5, first.delaySeconds());
    assertEquals(ProviderErrorCategory.TIMEOUT_UNKNOWN.name(), first.category());

    assertEquals(10, NetworkRetryPolicy.classify(new TimeoutException(), 2).delaySeconds());
    assertEquals(20, NetworkRetryPolicy.classify(new TimeoutException(), 3).delaySeconds());
    assertEquals(40, NetworkRetryPolicy.classify(new TimeoutException(), 4).delaySeconds());
  }

  @Test
  void transientApiFailuresRetry() {
    assertTrue(
        NetworkRetryPolicy.classify(
                new ProxmoxApiException(ProxmoxApiException.Kind.SERVER_ERROR, 503, "boom"), 1)
            .retryable());
    assertTrue(
        NetworkRetryPolicy.classify(
                new ProxmoxApiException(ProxmoxApiException.Kind.NETWORK, -1, "reset"), 1)
            .retryable());
    assertTrue(
        NetworkRetryPolicy.classify(
                new ProxmoxApiException(ProxmoxApiException.Kind.TIMEOUT, -1, "slow"), 1)
            .retryable());
  }

  @Test
  void conflictRetriesForConcurrentWriters() {
    NetworkRetryPolicy.Decision decision =
        NetworkRetryPolicy.classify(
            new ProxmoxApiException(
                ProxmoxApiException.Kind.CONFLICT, 500, "zone 'z' already exists"),
            1);

    assertTrue(decision.retryable());
    assertEquals(ProviderErrorCategory.CONFLICT.name(), decision.category());
  }

  @Test
  void permissionDenialIsTerminal() {
    NetworkRetryPolicy.Decision decision =
        NetworkRetryPolicy.classify(
            new ProxmoxApiException(ProxmoxApiException.Kind.FORBIDDEN, 403, "denied"), 1);

    assertFalse(decision.retryable());
    assertEquals(ProviderErrorCategory.PERMISSION_DENIED.name(), decision.category());
    assertTrue(decision.redactedMessage().contains("denied"));
  }

  @Test
  void invalidTopologyIsTerminal() {
    assertFalse(
        NetworkRetryPolicy.classify(
                new ProxmoxApiException(ProxmoxApiException.Kind.INVALID_REQUEST, 400, "bad"), 1)
            .retryable());
    assertFalse(
        NetworkRetryPolicy.classify(
                new ProxmoxApiException(ProxmoxApiException.Kind.NOT_FOUND, 404, "gone"), 1)
            .retryable());
    assertFalse(
        NetworkRetryPolicy.classify(new IllegalArgumentException("bad cidr"), 1).retryable());
  }

  @Test
  void unsupportedOperationsAreTerminal() {
    NetworkRetryPolicy.Decision decision =
        NetworkRetryPolicy.classify(new UnsupportedOperationException("not yet"), 1);

    assertFalse(decision.retryable());
    assertEquals(ProviderErrorCategory.UNSUPPORTED.name(), decision.category());
  }

  @Test
  void providerExceptionHonorsItsRetryableFlag() {
    NetworkProviderException retryable =
        new NetworkProviderException(ProviderErrorCategory.UNAVAILABLE, "edge down");
    assertTrue(NetworkRetryPolicy.classify(retryable, 1).retryable());

    NetworkProviderException terminal =
        new NetworkProviderException(ProviderErrorCategory.PERMISSION_DENIED, "nope");
    assertFalse(NetworkRetryPolicy.classify(terminal, 1).retryable());
  }

  @Test
  void wrappedFailuresAreUnwrapped() {
    ExecutionException wrapped =
        new ExecutionException(new TimeoutException("slow cluster"));

    assertTrue(NetworkRetryPolicy.classify(wrapped, 1).retryable());
  }

  @Test
  void exhaustedBudgetIsTerminal() {
    NetworkRetryPolicy.Decision decision =
        NetworkRetryPolicy.classify(new TimeoutException("slow"), NetworkRetryPolicy.MAX_ATTEMPTS);

    assertFalse(decision.retryable());
    assertTrue(decision.redactedMessage().contains("retry budget exhausted"));
  }

  @Test
  void secretsNeverSurviveClassification() {
    ProxmoxApiException leaky =
        new ProxmoxApiException(
            ProxmoxApiException.Kind.SERVER_ERROR, 500, "failed for PVE:TopSecretTicketValue");

    NetworkRetryPolicy.Decision decision = NetworkRetryPolicy.classify(leaky, 1);

    assertFalse(decision.redactedMessage().contains("TopSecretTicketValue"));
  }
}
