/*
 * Copyright 2015-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.roles;

import io.atomix.raft.RaftError;
import io.atomix.raft.RaftError.Type;
import io.atomix.raft.RaftServer;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.InstallResponse;
import io.atomix.raft.protocol.InternalAppendRequest;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.JoinResponse;
import io.atomix.raft.protocol.LeadershipTransferInitiateRequest;
import io.atomix.raft.protocol.LeadershipTransferInitiateResponse;
import io.atomix.raft.protocol.LeaveRequest;
import io.atomix.raft.protocol.LeaveResponse;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.PollResponse;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReadConfigurationRequest;
import io.atomix.raft.protocol.ReadConfigurationResponse;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TimeoutNowRequest;
import io.atomix.raft.protocol.TimeoutNowResponse;
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.protocol.TransferResponse;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.protocol.VoteResponse;
import io.atomix.raft.storage.system.Configuration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Inactive state. */
public class InactiveRole extends AbstractRole {

  public InactiveRole(final RaftContext context) {
    super(context);
  }

  @Override
  public RaftServer.Role role() {
    return RaftServer.Role.INACTIVE;
  }

  @Override
  public CompletableFuture<ConfigureResponse> onConfigure(final ConfigureRequest request) {
    raft.checkThread();
    logRequest(request);
    final var awaitingConfiguration = raft.getCluster().isAwaitingConfiguration();
    if (awaitingConfiguration) {
      final var rejection = rejectionOfConfiguration(request);
      if (rejection != null) {
        return CompletableFuture.completedFuture(
            logResponse(
                ConfigureResponse.builder()
                    .withStatus(RaftResponse.Status.ERROR)
                    .withError(RaftError.Type.CONFIGURATION_ERROR, rejection)
                    .build()));
      }
    }
    // A leader of an earlier term can send a configuration that it never committed. The entries
    // of its successor may be compacted by now, so nothing here could tell that it was abandoned.
    if (request.term() < raft.getTerm()) {
      return CompletableFuture.completedFuture(
          logResponse(
              ConfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      RaftError.Type.ILLEGAL_MEMBER_STATE,
                      "Expected a configuration of term %d or later, but it is of term %d"
                          .formatted(raft.getTerm(), request.term()))
                  .withTerm(raft.getTerm())
                  .build()));
    }
    updateTermAndLeader(request.term(), request.leader());

    // Store the term that identifies the configuration, not the term it was disseminated under, so
    // that Configuration#term() means the same thing here as on the member that appended the entry.
    // A leader that predates the configurationTerm field sends 0; fall back to its current term,
    // which is the ambiguous value this member would have stored before. The initial configuration
    // at index 0 always has term 0, also when a leader on an older version sends another term. No
    // entry at index 0 can correct a wrong stored term.
    final long configurationTerm;
    if (request.index() == 0) {
      configurationTerm = 0;
    } else if (request.configurationTerm() > 0) {
      configurationTerm = request.configurationTerm();
    } else {
      configurationTerm = request.term();
    }
    final var configuration =
        new Configuration(
            request.index(),
            configurationTerm,
            request.timestamp(),
            request.newMembers(),
            request.oldMembers() != null ? request.oldMembers() : List.of(),
            false,
            request.fenced(),
            request.membershipVersion());

    // Configure the cluster membership. This will cause this server to transition to the
    // appropriate state if its type has changed.
    raft.getCluster().configure(configuration);

    return CompletableFuture.completedFuture(
        logResponse(ConfigureResponse.builder().withStatus(RaftResponse.Status.OK).build()));
  }

  /**
   * A server that started without a configuration has no log, and no record of its last vote, so it
   * must not vote until the leader has promoted it. It takes only a configuration in which it is a
   * passive member of its own incarnation, and so is not a voter, nor a member of an earlier life.
   *
   * @return why the configuration is rejected, or null if it is accepted
   */
  private String rejectionOfConfiguration(final ConfigureRequest request) {
    final var localId = raft.getCluster().getLocalMember().memberId();
    final var incarnation = raft.getLocalIncarnation();

    final var local =
        request.newMembers().stream().filter(m -> m.memberId().equals(localId)).findFirst();
    if (local.isEmpty()) {
      return "Expected a configuration with member %s, as it started without one, but it has not"
          .formatted(localId);
    }
    if (local.get().getType() != RaftMember.Type.PASSIVE) {
      return "Expected a configuration with member %s as PASSIVE, as it started without one, but it has it as %s"
          .formatted(localId, local.get().getType());
    }
    if (local.get().incarnation() != incarnation) {
      return "Expected a configuration with incarnation %d of member %s, but it has incarnation %d"
          .formatted(incarnation, localId, local.get().incarnation());
    }
    if (request.oldMembers() != null) {
      for (final var old : request.oldMembers()) {
        if (old.memberId().equals(localId) && old.incarnation() != incarnation) {
          return "Expected the old members of a configuration to have incarnation %d of member %s, but they have incarnation %d"
              .formatted(incarnation, localId, old.incarnation());
        }
        // a voter of the old members votes until the joint configuration is left
        if (old.memberId().equals(localId) && old.getType() != RaftMember.Type.PASSIVE) {
          return "Expected the old members of a configuration to have member %s as PASSIVE, as it started without one, but they have it as %s"
              .formatted(localId, old.getType());
        }
      }
    }
    return null;
  }

  @Override
  public CompletableFuture<InstallResponse> onInstall(final InstallRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            InstallResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<ReconfigureResponse> onReconfigure(final ReconfigureRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            ReconfigureResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<ForceConfigureResponse> onForceConfigure(
      final ForceConfigureRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            ForceConfigureResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<JoinResponse> onJoin(final JoinRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            JoinResponse.builder().withStatus(Status.ERROR).withError(Type.UNAVAILABLE).build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<LeaveResponse> onLeave(final LeaveRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            LeaveResponse.builder().withStatus(Status.ERROR).withError(Type.UNAVAILABLE).build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<ReadConfigurationResponse> onReadConfiguration(
      final ReadConfigurationRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            ReadConfigurationResponse.builder()
                .withStatus(Status.ERROR)
                .withError(Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<TransferResponse> onTransfer(final TransferRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            TransferResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<TimeoutNowResponse> onTimeoutNow(final TimeoutNowRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            TimeoutNowResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<LeadershipTransferInitiateResponse> onLeadershipTransferInitiate(
      final LeadershipTransferInitiateRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            LeadershipTransferInitiateResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<AppendResponse> onAppend(final InternalAppendRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            AppendResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<PollResponse> onPoll(final PollRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            PollResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }

  @Override
  public CompletableFuture<VoteResponse> onVote(final VoteRequest request) {
    logRequest(request);
    final var result =
        logResponse(
            VoteResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.UNAVAILABLE)
                .build());
    return CompletableFuture.completedFuture(result);
  }
}
