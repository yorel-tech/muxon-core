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

import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.yorel.muxon.grpc.plugin.v1.CheckApprover;
import com.yorel.muxon.grpc.plugin.v1.CheckDecision;
import com.yorel.muxon.grpc.plugin.v1.CheckNoteLevel;
import com.yorel.muxon.grpc.plugin.v1.CheckRequest;
import com.yorel.muxon.grpc.plugin.v1.CheckResponse;
import com.yorel.muxon.grpc.plugin.v1.PluginCheckServiceGrpc;
import com.yorel.muxon.plugins.PluginConnections;
import com.yorel.muxon.plugins.PluginConnections.Context;
import com.yorel.muxon.plugins.PluginConnections.Kind;
import com.yorel.muxon.plugins.PluginManifest;
import com.yorel.muxon.plugins.PluginUnavailableException;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.stereotype.Component;

/**
 * Asks plugins about a request before it is carried out. What an answer means for the request is up
 * to the caller, also when a plugin did not answer.
 */
@Component
public class PluginChecks {

  static final Duration TIME_LIMIT = Duration.ofSeconds(2);

  private final ActivePlugins plugins;
  private final PluginConnections connections;

  public PluginChecks(ActivePlugins plugins, PluginConnections connections) {
    this.plugins = plugins;
    this.connections = connections;
  }

  /**
   * @param requesterPermissions all actions of the requester. A plugin gets only its own.
   * @param preview nothing is being requested yet
   * @param approved somebody approved this request before
   * @param content defined by the kind
   */
  public record Question(
      String kind,
      UUID tenantId,
      Set<String> requesterPermissions,
      boolean preview,
      boolean approved,
      Message content) {}

  public enum Decision {
    ALLOW,
    NEEDS_APPROVAL,
    REFUSE
  }

  public enum Approver {
    TENANT,
    PLATFORM
  }

  public record Note(String label, String text, boolean warning) {}

  /**
   * @param approver only with {@code NEEDS_APPROVAL}
   */
  public record Answer(
      Decision decision, Approver approver, String code, String reason, List<Note> notes) {}

  /**
   * What came back from one plugin.
   *
   * @param answer null when the plugin did not answer
   * @param problem why it did not answer
   * @param refuseWhenUnavailable the setting of the plugin for that case
   */
  public record Result(
      String plugin,
      String displayName,
      Answer answer,
      String problem,
      boolean refuseWhenUnavailable) {
    public boolean answered() {
      return answer != null;
    }
  }

  /** Whether any plugin wants to be asked about this kind. */
  public boolean asksAbout(String kind) {
    return plugins.all().stream().anyMatch(p -> wants(p, kind));
  }

  private static boolean wants(ActivePlugin plugin, String kind) {
    return plugin.has(PluginManifest.CHECK) && plugin.manifest().checkedKinds().contains(kind);
  }

  /** Asks all plugins that name the kind at the same time. The results are ordered by name. */
  public List<Result> ask(Question question) {
    List<ActivePlugin> asked =
        plugins.all().stream()
            .filter(p -> wants(p, question.kind()))
            .sorted(Comparator.comparing(ActivePlugin::name))
            .toList();
    if (asked.size() <= 1) {
      return asked.stream().map(p -> ask(p, question)).toList();
    }
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Result>> results =
          asked.stream().map(p -> threads.submit(() -> ask(p, question))).toList();
      return results.stream().map(PluginChecks::await).toList();
    }
  }

  private static Result await(Future<Result> result) {
    try {
      return result.get();
    } catch (ExecutionException e) {
      throw new IllegalStateException(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Stopped while a plugin was asked", e);
    }
  }

  private Result ask(ActivePlugin plugin, Question question) {
    try {
      if (plugin.degraded()) {
        throw new PluginUnavailableException("The plugin " + plugin.name() + " is down");
      }
      return result(plugin, answer(plugin, question), null);
    } catch (PluginUnavailableException e) {
      return result(plugin, null, e.getMessage());
    }
  }

  private static Result result(ActivePlugin plugin, Answer answer, String problem) {
    return new Result(
        plugin.name(),
        plugin.manifest().displayName(),
        answer,
        problem,
        plugin.refuseWhenUnavailable());
  }

  private Answer answer(ActivePlugin plugin, Question question) {
    CheckRequest request =
        CheckRequest.newBuilder()
            .setKind(question.kind())
            .setTenantId(question.tenantId().toString())
            .addAllRequesterPermissions(
                plugin.ownOf(question.requesterPermissions()).stream().sorted().toList())
            .setPreview(question.preview())
            .setApproved(question.approved())
            .setContent(Any.pack(question.content()))
            .build();
    CheckResponse response =
        connections.call(
            plugin.target(),
            Kind.CHECK,
            TIME_LIMIT,
            new Context(question.tenantId().toString(), null),
            (channel, deadline) ->
                PluginCheckServiceGrpc.newBlockingStub(channel)
                    .withDeadline(deadline)
                    .check(request));
    return new Answer(
        decision(plugin, response.getDecision()),
        approver(plugin, response),
        response.getCode(),
        response.getReason(),
        response.getNotesList().stream()
            .map(n -> new Note(n.getLabel(), n.getText(), n.getLevel() == CheckNoteLevel.WARNING))
            .toList());
  }

  private static Decision decision(ActivePlugin plugin, CheckDecision decision) {
    return switch (decision) {
      case ALLOW -> Decision.ALLOW;
      case NEEDS_APPROVAL -> Decision.NEEDS_APPROVAL;
      case REFUSE -> Decision.REFUSE;
      case CHECK_DECISION_UNSPECIFIED, UNRECOGNIZED -> throw invalid(plugin);
    };
  }

  private static Approver approver(ActivePlugin plugin, CheckResponse response) {
    if (response.getDecision() != CheckDecision.NEEDS_APPROVAL) {
      return null;
    }
    CheckApprover approver = response.getApprover();
    return switch (approver) {
      case TENANT -> Approver.TENANT;
      case PLATFORM -> Approver.PLATFORM;
      case CHECK_APPROVER_UNSPECIFIED, UNRECOGNIZED -> throw invalid(plugin);
    };
  }

  private static PluginUnavailableException invalid(ActivePlugin plugin) {
    return new PluginUnavailableException(
        "The plugin " + plugin.name() + " gave an answer that is not valid");
  }
}
