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

import com.google.common.base.Throwables;
import io.atomix.cluster.MemberId;
import io.atomix.raft.LeadershipTransferResult;
import io.atomix.raft.RaftError;
import io.atomix.raft.RaftError.Type;
import io.atomix.raft.RaftException;
import io.atomix.raft.RaftException.AppendFailureException;
import io.atomix.raft.RaftException.NoLeader;
import io.atomix.raft.RaftServer;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.cluster.impl.RaftMemberContext;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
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
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.protocol.TransferResponse;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.protocol.VoteResponse;
import io.atomix.raft.rebalance.LeadershipTransferRunner;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.raft.storage.log.entry.UnserializedApplicationEntry;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.zeebe.EntryValidator.ValidationResult;
import io.atomix.raft.zeebe.ZeebeLogAppender;
import io.atomix.utils.concurrent.Scheduled;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Leader state. */
public final class LeaderRole extends ActiveRole implements ZeebeLogAppender {

  private static final int MAX_APPEND_ATTEMPTS = 5;
  private final LeaderAppender appender;
  private final LeadershipTransferRunner leadershipTransferRunner;
  private Scheduled appendTimer;
  private long configuring;
  private volatile CompletableFuture<Void> commitInitialEntriesFuture;
  private ApplicationEntry lastZbEntry = null;
  private CompletableFuture<ReconfigureResponse> ongoingReconfigurationRequestFuture;
  // The joint configuration whose exit is in flight. A retry of its change still matches it once
  // the final configuration has added the fences of the leaving members.
  private Configuration leavingJointConfiguration;

  private final LeadershipTransferPauseGuard pauseGuard;

  public LeaderRole(final RaftContext context) {
    super(context);
    appender = new LeaderAppender(this);
    // The paused supplier reads the guard lazily; the guard is constructed just below.
    leadershipTransferRunner =
        new LeadershipTransferRunner(
            context,
            this,
            this::isPausedForTransfer,
            this::initializing,
            this::reconfigurationInProgress);
    pauseGuard =
        new LeadershipTransferPauseGuard(
            context,
            log,
            leadershipTransferRunner,
            this::isRunning,
            this::initializing,
            this::reconfigurationInProgress);
  }

  @Override
  public synchronized CompletableFuture<RaftRole> start() {
    raft.getRaftRoleMetrics()
        .setElectionLatency(System.currentTimeMillis() - raft.getLastHeartbeat());

    // Reset state for the leader.
    takeLeadership();

    // Append an initial no-op entry to the log, so that the leader can commit its log prefix.
    appendInitialEntries();
    commitInitialEntriesFuture = commitInitialEntries();
    // A forced or joint configuration is left by appending an entry anyway. Appending the first
    // entry instead would leave it as a side effect, and a reconfiguration accepted in between
    // would then get the exit entry appended on top of its uncommitted joint entry.
    if (raft.isSystemPartition()
        && !jointConsensus()
        && !forcedConfiguration()
        && !hasConfigurationEntry()) {
      // The leadership is announced and other entries are appended only when this future
      // completes, so the configuration entry comes before both.
      commitInitialEntriesFuture =
          commitInitialEntriesFuture.thenCompose(ignored -> commitFirstConfiguration());
    }
    lastZbEntry = findLastZeebeEntry();

    if (jointConsensus() || forcedConfiguration()) {
      // Come out of joint consensus or forced configuration - but only once the no-op entry has
      // committed, which commits the recovered configuration entry below it under that
      // configuration's own quorum. That mirrors the normal path, where leaveJointConsensus runs
      // from the commit of the joint entry it appended. Appending the final configuration any
      // earlier would let it, and the joint entry with it, commit under the new members' quorum
      // alone, dropping the old members' majority that joint consensus exists to keep. The same
      // rule keeps onReconfigure from accepting changes while initializing().
      commitInitialEntriesFuture.whenCompleteAsync(
          (ignored, error) -> {
            if (error != null || !isRunning()) {
              // The no-op entry did not commit, or the role was stopped before it did, e.g.
              // because the server stepped down or shut down. Do not append as an ex-leader; the
              // next elected leader resumes the exit from joint consensus. commitInitialEntries
              // steps down on its own when the commit fails, so there is nothing more to do here.
              return;
            }
            ongoingReconfigurationRequestFuture = new CompletableFuture<>();
            leaveJointConsensus();
          },
          raft.getThreadContext());
    }

    return super.start().thenRun(this::startTimers).thenApply(v -> this);
  }

  @Override
  public synchronized CompletableFuture<Void> stop() {
    raft.resetLastHeartbeat();
    // Close open resources (eg:- journal readers) used for replication by the leader
    raft.getCluster().getReplicationTargets().forEach(RaftMemberContext::closeReplicationContext);

    return super.stop()
        .thenRun(appender::close)
        .thenRun(this::cancelTimers)
        .thenRun(this::stepDown);
  }

  @Override
  public RaftServer.Role role() {
    return RaftServer.Role.LEADER;
  }

  @Override
  public CompletableFuture<ReconfigureResponse> onReconfigure(final ReconfigureRequest request) {
    raft.checkThread();
    logRequest(request);

    // Configuration changes should not be allowed until the leader has committed a no-op entry.
    // See https://groups.google.com/forum/#!topic/raft-dev/t4xj6dJTP6E
    if (initializing()) {
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(Type.CONFIGURATION_ERROR, "Not ready to make configuration changes")
                  .build()));
    }

    if (isPausedForTransfer()) {
      // A configuration entry would move the frozen log head the desired leader is catching up to,
      // so reject it (subject to retries). Force reconfiguration steps the leader down, which
      // clears the pause, so it is not gated here.
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      Type.CONFIGURATION_ERROR,
                      "Cannot reconfigure while paused for a leadership transfer")
                  .build()));
    }

    // If another configuration change is already under way, reject the configuration. A forced
    // configuration counts: its exit is queued behind the no-op commit, the same moment
    // initializing() stops rejecting requests, so without this gate a request could race the
    // queued exit for the single in-flight change.
    if (reconfigurationInProgress()) {
      /*
       If the request is a duplicate, return the current future. This is essential for completing
       the join of a second member into a single-member cluster. During a join retry, if the
       joining member receives an error, it may shut down the Raft partition and restart. In such
       cases, the reconfiguration request cannot complete because the joining member might already
       be part of the quorum and must be active to commit the configuration change.

       There is no future to return when the configuration change was not requested from this
       leader role: a leader that recovered a joint configuration resumes its exit from a task
       that start() runs once the no-op entry has committed, and until then there is nothing to
       hook onto. Reject the request as retriable instead of returning null.
      */
      if (isDuplicateReconfigureRequest(request) && ongoingReconfigurationRequestFuture != null) {
        return ongoingReconfigurationRequestFuture;
      }
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      Type.CONFIGURATION_ERROR, "Another configuration change is in progress")
                  .build()));
    }

    // If the configuration request index is less than the last known configuration index for
    // the leader, fail the request to ensure servers can't reconfigure an old configuration.
    final var configuration = raft.getCluster().getConfiguration();
    final var configurationTerm = raft.getCluster().getConfigurationTerm();
    // Report which half is stale. Both mean "you are not amending the configuration I have", but
    // they need different reactions: a stale index means the requester has to be configured up to
    // the current one first, while a matching index with a different term means the two disagree
    // about which configuration sits at that index, which no amount of retrying resolves on its
    // own.
    if (request.index() > 0 && request.index() < configuration.index()) {
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      RaftError.Type.CONFIGURATION_ERROR,
                      "Stale configuration index %d, expected at least %d"
                          .formatted(request.index(), configuration.index()))
                  .build()));
    }
    if (request.term() != configurationTerm) {
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      RaftError.Type.CONFIGURATION_ERROR,
                      "Stale configuration term %d at index %d, expected %d"
                          .formatted(request.term(), request.index(), configurationTerm))
                  .build()));
    }

    // Write a new configuration entry with the updated member list.
    final var currentMembers = raft.getCluster().getMembers();
    final var updatedMembers = request.members();

    // A configuration with members but no ACTIVE ones could neither elect a leader nor commit
    // entries, permanently stranding the remaining members. The empty configuration stays allowed:
    // it is the result of the last member leaving when scaling a partition down to zero.
    final var hasActiveMember =
        updatedMembers.stream().anyMatch(member -> member.getType() == RaftMember.Type.ACTIVE);
    if (!updatedMembers.isEmpty() && !hasActiveMember) {
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(
                      Type.CONFIGURATION_ERROR,
                      "Requested configuration %s must be empty or have at least one active member"
                          .formatted(updatedMembers))
                  .build()));
    }

    if (raft.isSystemPartition()) {
      final var targetError = validateSystemPartitionTarget(configuration, request);
      if (targetError != null) {
        return CompletableFuture.completedFuture(
            logResponse(
                ReconfigureResponse.builder()
                    .withStatus(RaftResponse.Status.ERROR)
                    .withError(Type.CONFIGURATION_ERROR, targetError)
                    .build()));
      }
    }

    if (Configuration.equalMembership(
        currentMembers,
        configuration.fenced(),
        configuration.membershipVersion(),
        updatedMembers,
        request.fenced(),
        request.membershipVersion())) {
      return CompletableFuture.completedFuture(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(Status.OK)
                  .withIndex(configuration.index())
                  .withTerm(configuration.term())
                  .withTime(configuration.time())
                  .withMembers(currentMembers)
                  .withFenced(configuration.fenced())
                  .withMembershipVersion(configuration.membershipVersion())
                  .build()));
    }

    // Gate promotions of existing members to ACTIVE on the member being caught up: it joins the
    // commit quorum as soon as the joint configuration is appended, so a promoted member lagging
    // far behind would stall commits until it caught up. The gate bounds that stall window with
    // the byte-exact replication lag rather than an entry count: the stall is bytes divided by
    // replication bandwidth (entries range from tens of bytes to full batches, and entry counts
    // are blind to a pending snapshot install, which the byte lag includes - a member
    // mid-install is rejected by construction). Only in-configuration non-ACTIVE -> ACTIVE type
    // changes are gated; members that are not part of the current configuration at all -
    // brand-new one-shot ACTIVE joiners, the current production join path - are unaffected.
    // CONFIGURATION_ERROR makes the requester fail fast and retry the whole promotion (see
    // DefaultRaftMember#configure), unlike the internally retried NO_LEADER/UNAVAILABLE/
    // PROTOCOL_ERROR responses.
    for (final var updatedMember : updatedMembers) {
      if (updatedMember.getType() != RaftMember.Type.ACTIVE) {
        continue;
      }
      final var currentMember =
          configuration.newMembers().stream()
              .filter(member -> member.memberId().equals(updatedMember.memberId()))
              .findAny();
      if (currentMember.isEmpty() || currentMember.get().getType() == RaftMember.Type.ACTIVE) {
        continue;
      }
      final var memberContext = raft.getCluster().getMemberContext(updatedMember.memberId());
      // Requiring a positive match index closes an optimism window right after a leadership
      // change: resetState zeroes the replication lag and opens the replication reader at the
      // end of the log, so a far-behind member briefly reads as lag 0 until its first probe
      // response repositions the reader and recalculates the lag from its actual position
      // (RaftMemberContext#reset). The match index is also per-leadership and only ever set by a
      // real acknowledgement, so a rejection here has already made the lag exact for the retry.
      //
      // A member that acknowledged everything committed is caught up regardless of its byte lag:
      // what is left to ship is the leader's uncommitted tail, which flow control keeps small. The
      // byte lag alone would not do here, because for a PASSIVE member it counts that whole
      // uncommitted tail - the leader replicates to it from a committed reader, whose
      // bytesUntilEnd() measures to the end of the journal - so a fully caught-up PASSIVE member
      // could never work its lag off and its promotion would be rejected forever.
      final var caughtUp =
          memberContext != null
              && memberContext.getMatchIndex() > 0
              && (memberContext.getMatchIndex() >= raft.getCommitIndex()
                  || memberContext.getReplicationLagBytes() <= raft.getPromotionLagThreshold());
      if (!caughtUp) {
        return CompletableFuture.completedFuture(
            logResponse(
                ReconfigureResponse.builder()
                    .withStatus(RaftResponse.Status.ERROR)
                    .withError(
                        Type.CONFIGURATION_ERROR,
                        "Cannot promote %s to ACTIVE because it is not caught up (match index %s, commit index %d, replication lag %s bytes, threshold %d bytes)"
                            .formatted(
                                updatedMember.memberId(),
                                memberContext == null
                                    ? "unknown"
                                    : String.valueOf(memberContext.getMatchIndex()),
                                raft.getCommitIndex(),
                                memberContext == null
                                    ? "unknown"
                                    : String.valueOf(memberContext.getReplicationLagBytes()),
                                raft.getPromotionLagThreshold()))
                    .build()));
      }
    }

    ongoingReconfigurationRequestFuture = new CompletableFuture<>();
    leavingJointConfiguration = null;
    configure(updatedMembers, currentMembers, request.fenced(), request.membershipVersion())
        .whenComplete(
            (jointConsensusIndex, jointConsensusError) -> {
              if (jointConsensusError == null) {
                leaveJointConsensus();
              } else {
                ongoingReconfigurationRequestFuture.complete(
                    logResponse(
                        ReconfigureResponse.builder()
                            .withStatus(RaftResponse.Status.ERROR)
                            .withError(
                                RaftError.Type.PROTOCOL_ERROR, jointConsensusError.getMessage())
                            .build()));
              }
            });
    return ongoingReconfigurationRequestFuture;
  }

  @Override
  public CompletableFuture<ForceConfigureResponse> onForceConfigure(
      final ForceConfigureRequest request) {

    final var answerToDelayed = answerToDelayedForcedRequest(request);
    if (answerToDelayed != null) {
      return CompletableFuture.completedFuture(logResponse(answerToDelayed));
    }
    // Do not force-configure when you are leader.
    raft.transition(Role.FOLLOWER);
    return super.onForceConfigure(request);
  }

  @Override
  public CompletableFuture<JoinResponse> onJoin(final JoinRequest request) {
    raft.checkThread();
    final var currentConfiguration = raft.getCluster().getConfiguration();

    // Joining must never demote a member that is already part of the configuration: for example,
    // a crash-recovery retry of join(PROMOTABLE) must not downgrade a member that was promoted to
    // ACTIVE in the meantime. Strictly greater is deliberate: an equal-type duplicate must keep
    // falling through to onReconfigure's duplicate handling, which returns the ongoing
    // reconfiguration future and completes the join only when the configuration commits -
    // acknowledging it here would weaken the join's completion semantics while the member's own
    // first join is still an in-flight joint configuration.
    //
    // Only a stable, committed configuration may be acknowledged from here: configurations take
    // effect as soon as they are appended, so this view also reflects entries a later leader can
    // still truncate, and this response - unlike a rejection - is final for the joiner. While a
    // configuration change is in flight, or while this leader has not committed its initial entry
    // yet, fall through to onReconfigure, which returns the ongoing reconfiguration future for a
    // duplicate and otherwise rejects with a retriable CONFIGURATION_ERROR.
    final var existingMember =
        currentConfiguration.newMembers().stream()
            .filter(member -> member.memberId().equals(request.joiningMember().memberId()))
            .findAny();
    if (existingMember.isPresent()
        && existingMember.get().getType().ordinal() > request.joiningMember().getType().ordinal()
        && !initializing()
        && !configuring()
        && !jointConsensus()) {
      return CompletableFuture.completedFuture(
          logResponse(
              JoinResponse.builder()
                  .withStatus(Status.OK)
                  .withIndex(currentConfiguration.index())
                  .build()));
    }

    return onReconfigure(
            ReconfigureRequest.builder()
                .withIndex(currentConfiguration.index())
                // The same term the validation in onReconfigure expects, see
                // RaftClusterContext#getConfigurationTerm: this request is built from the leader's
                // own configuration, so it must never be rejected as stale.
                .withTerm(raft.getCluster().getConfigurationTerm())
                .withMembers(currentConfiguration.newMembers())
                .withFenced(currentConfiguration.fenced())
                .withMembershipVersion(currentConfiguration.membershipVersion())
                // Override the joining member with the new type. A join does not change the
                // incarnation: an existing member keeps the one it has in the configuration.
                .withMember(
                    existingMember
                        .<RaftMember>map(
                            member ->
                                new DefaultRaftMember(
                                    request.joiningMember().memberId(),
                                    request.joiningMember().getType(),
                                    request.joiningMember().getLastUpdated(),
                                    member.incarnation()))
                        .orElse(request.joiningMember()))
                .from(raft.getCluster().getLocalMember().memberId().id())
                .build())
        .handle(
            (reconfigureResponse, throwable) -> {
              if (throwable != null) {
                return JoinResponse.builder()
                    .withStatus(Status.ERROR)
                    .withError(Type.PROTOCOL_ERROR, throwable.getMessage())
                    .build();
              }
              if (reconfigureResponse.status() == Status.OK) {
                return JoinResponse.builder()
                    .withStatus(Status.OK)
                    .withIndex(reconfigureResponse.index())
                    .build();
              } else {
                return JoinResponse.builder()
                    .withStatus(Status.ERROR)
                    .withError(reconfigureResponse.error())
                    .build();
              }
            });
  }

  @Override
  public CompletableFuture<ReadConfigurationResponse> onReadConfiguration(
      final ReadConfigurationRequest request) {
    raft.checkThread();
    logRequest(request);
    if (commitInitialEntriesFuture.state() != Future.State.SUCCESS) {
      return CompletableFuture.completedFuture(noLeaderForRead());
    }
    // A sole voter already has a quorum. Waiting for a passive replica would block recovery.
    if (raft.getCluster().isSingleMemberCluster()) {
      return CompletableFuture.completedFuture(currentConfigurationResponse());
    }
    // Without a target that is not fenced, appendEntries() completes at once, while no quorum
    // confirmed this leader, as when the other voter is another incarnation of this member.
    if (!appender.hasReplicableTarget()) {
      return CompletableFuture.completedFuture(noLeaderForRead());
    }
    final long term = raft.getTerm();
    final var configuration = raft.getCluster().getConfiguration();
    return appender
        .appendEntries()
        .orTimeout(raft.getElectionTimeout().toMillis(), TimeUnit.MILLISECONDS)
        .handle(
            (ignored, error) ->
                error != null
                        || !isRunning()
                        || !raft.isLeader()
                        || raft.getTerm() != term
                        || raft.getCluster().getConfiguration() != configuration
                    ? noLeaderForRead()
                    : currentConfigurationResponse())
        .thenApply(this::logResponse);
  }

  private ReadConfigurationResponse noLeaderForRead() {
    return ReadConfigurationResponse.builder()
        .withStatus(Status.ERROR)
        .withError(Type.NO_LEADER, "Could not confirm leadership for this configuration")
        .build();
  }

  private ReadConfigurationResponse currentConfigurationResponse() {
    final var configuration = raft.getCluster().configurationView();
    return configuration == null
        ? ReadConfigurationResponse.builder()
            .withStatus(Status.ERROR)
            .withError(Type.UNAVAILABLE, "Expected a configuration, but the leader has none")
            .build()
        : ReadConfigurationResponse.builder()
            .withStatus(Status.OK)
            .withConfiguration(configuration)
            .build();
  }

  @Override
  public CompletableFuture<LeaveResponse> onLeave(final LeaveRequest request) {
    raft.checkThread();
    final var currentConfiguration = raft.getCluster().getConfiguration();
    final var leaving = request.leavingMember();

    // A late leave of a replaced incarnation must not remove the member that replaced it.
    if (raft.isFencingEnabled()
        && currentConfiguration.newMembers().stream()
            .anyMatch(
                member ->
                    member.memberId().equals(leaving.memberId())
                        && member.incarnation() != leaving.incarnation())) {
      return CompletableFuture.completedFuture(
          logResponse(
              LeaveResponse.builder()
                  .withStatus(Status.ERROR)
                  .withError(
                      Type.CONFIGURATION_ERROR,
                      "Expected incarnation %d of %s to leave, but the configuration has another"
                          .formatted(leaving.incarnation(), leaving.memberId()))
                  .build()));
    }

    final var updatedMembers =
        currentConfiguration.newMembers().stream()
            .filter(member -> !member.memberId().equals(leaving.memberId()))
            .toList();
    return onReconfigure(
            ReconfigureRequest.builder()
                .withIndex(currentConfiguration.index())
                // See onJoin: the leader's own request must not be rejected as stale.
                .withTerm(raft.getCluster().getConfigurationTerm())
                .withMembers(updatedMembers)
                .withFenced(currentConfiguration.fenced())
                .withMembershipVersion(currentConfiguration.membershipVersion())
                .from(raft.getCluster().getLocalMember().memberId().id())
                .build())
        .handle(
            (reconfigureResponse, throwable) -> {
              if (throwable != null) {
                return LeaveResponse.builder()
                    .withStatus(Status.ERROR)
                    .withError(Type.PROTOCOL_ERROR, throwable.getMessage())
                    .build();
              }
              if (reconfigureResponse.status() == Status.OK) {
                return LeaveResponse.builder().withStatus(Status.OK).build();
              } else {
                return LeaveResponse.builder()
                    .withStatus(Status.ERROR)
                    .withError(reconfigureResponse.error())
                    .build();
              }
            });
  }

  @Override
  public CompletableFuture<PollResponse> onPoll(final PollRequest request) {
    logRequest(request);

    // If a member sends a PollRequest to the leader, that indicates that it likely healed from
    // a network partition and may have had its status set to UNAVAILABLE by the leader. In order
    // to ensure heartbeats are immediately stored to the member, update its status if necessary.
    final RaftMemberContext member = raft.getCluster().getMemberContext(request.candidate());
    if (member != null) {
      member.resetFailureCount();
    }

    return CompletableFuture.completedFuture(
        logResponse(
            PollResponse.builder()
                .withStatus(RaftResponse.Status.OK)
                .withTerm(raft.getTerm())
                .withAccepted(false)
                .build()));
  }

  private void leaveJointConsensus() {
    if (!isRunning() || !raft.isRunning()) {
      // This runs deferred - from the completion of the joint configuration's commit or from a
      // task scheduled in start() - so the role may have stopped or the server may have shut down
      // in the meantime. Do not append as an ex-leader; the next elected leader resumes the exit
      // from joint consensus (see start()). Both checks are needed: stepping down stops the role
      // but a closing server does not stop it before closing the log.
      ongoingReconfigurationRequestFuture.complete(
          logResponse(
              ReconfigureResponse.builder()
                  .withStatus(Status.ERROR)
                  .withError(Type.NO_LEADER, "Leader stopped before leaving joint consensus")
                  .build()));
      return;
    }
    // The final configuration keeps the membership version of the joint one. In the system
    // partition, it also fences the members that leave. It is the final configuration and not the
    // joint one that fences them, as a leaving voter still counts for the old quorum in the joint
    // phase. Every leader that ends a joint phase does this, also one that did not start it.
    final var joint = raft.getCluster().getConfiguration();
    leavingJointConfiguration = joint;
    final var fenced = withLeavingMembersFenced(joint);
    final var commit = configure(joint.newMembers(), List.of(), fenced, joint.membershipVersion());
    // The requester uses the returned term and index for its next change. Both must identify
    // the final entry, even if another leader appended the joint entry.
    final var configuration = raft.getCluster().getConfiguration();
    commit.whenComplete(
        (leftJointConsensusIndex, leftJointConsensusError) -> {
          if (leftJointConsensusError == null) {
            ongoingReconfigurationRequestFuture.complete(
                logResponse(
                    ReconfigureResponse.builder()
                        .withStatus(Status.OK)
                        .withIndex(leftJointConsensusIndex)
                        .withTerm(configuration.term())
                        .withTime(configuration.time())
                        .withMembers(configuration.newMembers())
                        .withFenced(configuration.fenced())
                        .withMembershipVersion(configuration.membershipVersion())
                        .build()));
          } else {
            ongoingReconfigurationRequestFuture.complete(
                logResponse(
                    ReconfigureResponse.builder()
                        .withStatus(Status.ERROR)
                        .withError(Type.PROTOCOL_ERROR, leftJointConsensusError.getMessage())
                        .build()));
          }
        });
  }

  /**
   * The fence list of the configuration that ends the joint phase. Outside the system partition it
   * is the fence list of the joint configuration. In the system partition it is that list, and each
   * member that is in the old members but not in the new members, with its incarnation. The
   * replaced incarnation of a member is such a member, as the new members have the member with
   * another incarnation.
   */
  private Collection<FencedMember> withLeavingMembersFenced(final Configuration joint) {
    if (!raft.isFencingEnabled()) {
      return joint.fenced();
    }
    final var fenced = new LinkedHashSet<>(joint.fenced());
    for (final var old : joint.oldMembers()) {
      if (!hasMember(joint.newMembers(), old.memberId(), old.incarnation())) {
        fenced.add(new FencedMember(old.memberId(), old.incarnation()));
      }
    }
    return List.copyOf(fenced);
  }

  /**
   * Checks the target of a change of the system partition.
   *
   * <ul>
   *   <li>The change keeps the fence entries and does not lower the membership version. A request
   *       that was made from an older view of the configuration, for example a request of another
   *       member, would undo them.
   *   <li>A fenced member is not a voter, and a fenced incarnation does not join again.
   *   <li>A member does not become inactive: an inactive member stays in the new members, so the
   *       end of the joint phase would not fence it. A removal drops the member instead.
   *   <li>A voter of the configuration is not fenced by the change: the joint configuration would
   *       stop replicating to it while the old members may need its acknowledgement. The change
   *       fences the members that it removes or replaces once the joint phase ends.
   *   <li>A member that has another incarnation than the configuration has for its id, or an id
   *       that the configuration does not have, is a new replica without data. It joins as passive
   *       member, and a later change promotes it when it has caught up.
   * </ul>
   *
   * @return the error, or null if the target is valid
   */
  private static String validateSystemPartitionTarget(
      final Configuration configuration, final ReconfigureRequest request) {
    // the version is an unsigned 64 bit integer in the log format
    if (Long.compareUnsigned(request.membershipVersion(), configuration.membershipVersion()) < 0) {
      return "Expected a membership version of at least %s, but got %s"
          .formatted(
              Long.toUnsignedString(configuration.membershipVersion()),
              Long.toUnsignedString(request.membershipVersion()));
    }
    final var fenced = new HashSet<>(request.fenced());
    for (final var current : configuration.fenced()) {
      if (!fenced.contains(current)) {
        return "Expected the fence list to keep %s, but it does not".formatted(current);
      }
    }
    for (final var current : configuration.newMembers()) {
      final var fence = new FencedMember(current.memberId(), current.incarnation());
      if (fenced.contains(fence)
          && !configuration.fenced().contains(fence)
          && (current.getType() == RaftMember.Type.ACTIVE
              || !hasMember(request.members(), current.memberId(), current.incarnation()))) {
        return "Cannot fence voter or departing member %s with incarnation %d: removed or replaced members are fenced when the joint phase ends"
            .formatted(current.memberId(), current.incarnation());
      }
    }
    for (final var member : request.members()) {
      if (member.getType() == RaftMember.Type.INACTIVE
          && configuration.newMembers().stream()
              .noneMatch(
                  current ->
                      current.getType() == RaftMember.Type.INACTIVE
                          && current.memberId().equals(member.memberId())
                          && current.incarnation() == member.incarnation())) {
        return "Cannot make member %s INACTIVE: remove it from the members, as a leave does, so that it is fenced"
            .formatted(member.memberId());
      }
      final var replaced =
          configuration.newMembers().stream()
              .anyMatch(
                  current ->
                      current.memberId().equals(member.memberId())
                          && current.incarnation() != member.incarnation());
      final var added =
          configuration.newMembers().stream()
              .noneMatch(current -> current.memberId().equals(member.memberId()));
      if ((replaced || added || member.getType() == RaftMember.Type.ACTIVE)
          && fenced.contains(new FencedMember(member.memberId(), member.incarnation()))) {
        return "Cannot use fenced incarnation %d of member %s as a voter or new member"
            .formatted(member.incarnation(), member.memberId());
      }
      if (replaced && member.getType() != RaftMember.Type.PASSIVE) {
        return "Expected the new incarnation %d of %s to join as PASSIVE, but it is %s"
            .formatted(member.incarnation(), member.memberId(), member.getType());
      }
      if (added && member.getType() != RaftMember.Type.PASSIVE) {
        return "Expected the new member %s to join as PASSIVE, but it is %s"
            .formatted(member.memberId(), member.getType());
      }
    }
    return null;
  }

  private static boolean hasMember(
      final Collection<RaftMember> members, final MemberId id, final long incarnation) {
    return members.stream()
        .anyMatch(member -> member.memberId().equals(id) && member.incarnation() == incarnation);
  }

  private boolean isDuplicateReconfigureRequest(final ReconfigureRequest request) {
    return isTargetOf(raft.getCluster().getConfiguration(), request)
        || (leavingJointConfiguration != null && isTargetOf(leavingJointConfiguration, request));
  }

  private static boolean isTargetOf(
      final Configuration configuration, final ReconfigureRequest request) {
    return Configuration.equalMembership(
        configuration.newMembers(),
        configuration.fenced(),
        configuration.membershipVersion(),
        request.members(),
        request.fenced(),
        request.membershipVersion());
  }

  private ApplicationEntry findLastZeebeEntry() {
    try (final RaftLogReader reader = raft.getLog().openUncommittedReader()) {
      reader.seekToAsqn(Long.MAX_VALUE);

      if (reader.hasNext()) {
        final IndexedRaftLogEntry lastEntry = reader.next();
        if (lastEntry != null && lastEntry.isApplicationEntry()) {
          return lastEntry.getApplicationEntry();
        }
      }
      return null;
    }
  }

  /** Cancels the timers. */
  private void cancelTimers() {
    if (appendTimer != null) {
      log.trace("Cancelling append timer");
      appendTimer.cancel();
    }
    leadershipTransferRunner.onLeaderStopped();
    // Paused mode always exits on a role transition (stop() runs when leadership is lost).
    pauseGuard.clear();
  }

  /**
   * Enters paused mode for a leadership transfer and sets a watchdog that steps this leader down if
   * {@link #resumeFromTransfer()} is not called within {@code resumeTimeout}. Returns the frozen
   * last log index, i.e. the catch-up target the desired leader must reach. See {@link
   * LeadershipTransferPauseGuard#pause}.
   *
   * @param pausedSinceMs epoch millis at which write admission was frozen
   * @throws IllegalStateException if already paused, if the leader is still initializing, or if the
   *     resumption deadline was already passed before this method was invoked
   * @throws ConfigurationChangeInProgressException if a Raft configuration change is in progress
   */
  public long pauseForTransfer(final Duration resumeTimeout, final long pausedSinceMs) {
    return pauseGuard.pause(resumeTimeout, pausedSinceMs);
  }

  /** Leaves paused mode after a coordinated leadership transfer. */
  public void resumeFromTransfer() {
    pauseGuard.resume();
  }

  /**
   * Completes once {@code memberId} has replicated up to {@code targetIndex}. The returned future
   * must only be completed or cancelled on the Raft thread. See {@link
   * LeaderAppender#awaitReplication}.
   */
  public CompletableFuture<Void> awaitReplication(final MemberId memberId, final long targetIndex) {
    raft.checkThread();
    return appender.awaitReplication(memberId, targetIndex);
  }

  /**
   * Hands leadership over to the given member, or steps down if that does not work, see {@link
   * LeadershipTransferRunner#handOffTo(MemberId)}.
   */
  public CompletableFuture<LeadershipTransferResult> handOffTo(final MemberId target) {
    return leadershipTransferRunner.handOffTo(target);
  }

  /** Whether the partition is currently frozen for a coordinated leadership transfer. */
  private boolean isPausedForTransfer() {
    return pauseGuard.isPaused();
  }

  /** Ensures the local server is not the leader. */
  private void stepDown() {
    if (raft.getLeader() != null && raft.getLeader().equals(raft.getCluster().getLocalMember())) {
      raft.setLeader(null);
    }
  }

  /** Sets the current node as the cluster leader. */
  private void takeLeadership() {
    raft.setLeader(raft.getCluster().getLocalMember().memberId());
    raft.getCluster()
        .getReplicationTargets()
        .forEach(member -> member.openReplicationContext(raft.getLog()));
  }

  /** Appends initial entries to the log to take leadership. */
  private void appendInitialEntries() {
    final long term = raft.getTerm();
    appendEntry(new RaftLogEntry(term, new InitialEntry()));
  }

  /**
   * Whether the log has the entry of the current configuration. The index of the configuration is
   * not enough: a follower takes a configuration from the leader before it gets its entry, so a
   * leader elected after a leader that stopped in between has the index of an entry that its log
   * does not have.
   */
  private boolean hasConfigurationEntry() {
    final var configuration = raft.getCluster().getConfiguration();
    if (configuration.index() == 0) {
      return false;
    }
    if (configuration.index() < raft.getLog().getFirstIndex()) {
      // compacted, so it was committed
      return true;
    }
    try (final RaftLogReader reader = raft.getLog().openUncommittedReader()) {
      reader.seek(configuration.index());
      if (!reader.hasNext()) {
        return false;
      }
      final var entry = reader.next();
      // not its term: the stored term of a configuration that a legacy request disseminated is the
      // term of the request, not of the entry
      return entry.index() == configuration.index() && entry.entry() instanceof ConfigurationEntry;
    }
  }

  /**
   * Appends a configuration entry with the members of the configuration that the partition started
   * with, and completes once it is committed. A partition that never changed its members has
   * configuration index 0, which hides from a probe that it exists. A leader of a later term finds
   * the entry in its log when the entry of an earlier leader survived, and appends it otherwise.
   */
  private CompletableFuture<Void> commitFirstConfiguration() {
    raft.checkThread();
    final var current = raft.getCluster().getConfiguration();
    final var future = new CompletableFuture<Void>();
    // The configuration is joint if the no-op of this leader restored a joint entry that its log
    // had, while it held the final configuration in memory: leaving members need their fence then.
    final var fenced = withLeavingMembersFenced(current);
    configure(current.newMembers(), List.of(), fenced, current.membershipVersion())
        .whenComplete(
            (index, error) -> {
              raft.checkThread();
              if (!isRunning()) {
                return;
              }
              if (error == null) {
                future.complete(null);
              } else {
                log.info("Failed to commit the first configuration entry, stepping down", error);
                raft.setLeader(null);
                raft.transition(RaftServer.Role.FOLLOWER);
              }
            });
    return future;
  }

  /** Commits a no-op entry to the log, ensuring any entries from a previous term are committed. */
  private CompletableFuture<Void> commitInitialEntries() {
    // The Raft protocol dictates that leaders cannot commit entries from previous terms until
    // at least one entry from their current term has been stored on a majority of servers. Thus,
    // we force entries to be appended up to the leader's no-op entry. The LeaderAppender will
    // ensure
    // that the commitIndex is not increased until the no-op entry (appender.index()) is committed.
    final CompletableFuture<Void> future = new CompletableFuture<>();
    appender
        .appendEntries(appender.getIndex())
        .whenComplete(
            (resultIndex, error) -> {
              raft.checkThread();
              if (isRunning()) {
                if (error == null) {
                  future.complete(null);
                } else {
                  log.info("Failed to commit the initial entry, stepping down");
                  raft.setLeader(null);
                  raft.transition(RaftServer.Role.FOLLOWER);
                }
              }
            });
    return future;
  }

  /** Starts sending AppendEntries requests to all cluster members. */
  private void startTimers() {
    // Set a timer that will be used to periodically synchronize with other nodes
    // in the cluster. This timer acts as a heartbeat to ensure this node remains
    // the leader.
    log.trace("Starting append timer on fix rate of {}", raft.getHeartbeatInterval());
    appendTimer =
        raft.getThreadContext()
            .schedule(Duration.ZERO, raft.getHeartbeatInterval(), this::appendMembers);
  }

  /**
   * Sends AppendEntries requests to members of the cluster that haven't heard from the leader in a
   * while.
   */
  private void appendMembers() {
    raft.checkThread();
    if (isRunning()) {
      appender.appendEntries();
      appender.stepDownIfQuorumUnreachable();
    }
  }

  /**
   * Returns a boolean value indicating whether a configuration is currently being committed.
   *
   * @return Indicates whether a configuration is currently being committed.
   */
  private boolean configuring() {
    return configuring > 0;
  }

  /**
   * Returns a boolean value indicating whether the leader is still being initialized.
   *
   * @return Indicates whether the leader is still being initialized.
   */
  private boolean initializing() {
    // If the leader index is 0 or is greater than the commitIndex, do not allow configuration
    // changes.
    // Configuration changes should not be allowed until the leader has committed a no-op entry.
    // See https://groups.google.com/forum/#!topic/raft-dev/t4xj6dJTP6E
    return appender.getIndex() == 0 || raft.getCommitIndex() < appender.getIndex();
  }

  private boolean jointConsensus() {
    return raft.getCluster().inJointConsensus();
  }

  /**
   * True while a configuration entry is appended but not yet committed, or while the current
   * configuration still has to be followed by another one: the final configuration after a joint
   * one, or the first regular configuration after a forced one.
   */
  private boolean reconfigurationInProgress() {
    return configuring() || jointConsensus() || forcedConfiguration();
  }

  private boolean forcedConfiguration() {
    return raft.getCluster().getConfiguration().force();
  }

  /** Commits the given configuration. */
  private CompletableFuture<Long> configure(
      final Collection<RaftMember> newMembers,
      final Collection<RaftMember> oldMembers,
      final Collection<FencedMember> fenced,
      final long membershipVersion) {
    raft.checkThread();

    final long term = raft.getTerm();

    final var configurationEntry =
        new ConfigurationEntry(
            System.currentTimeMillis(), newMembers, oldMembers, fenced, membershipVersion);
    final IndexedRaftLogEntry entry;
    try {
      entry = appendEntry(new RaftLogEntry(term, configurationEntry));
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }

    // Store the index of the configuration entry in order to prevent other configurations
    // from being logged and committed concurrently. This is an important safety property of Raft.
    configuring = entry.index();
    raft.getCluster()
        .configure(
            new Configuration(
                entry.index(),
                entry.term(),
                configurationEntry.timestamp(),
                configurationEntry.newMembers(),
                configurationEntry.oldMembers(),
                false,
                configurationEntry.fenced(),
                configurationEntry.membershipVersion()));

    return appender
        .appendEntries(entry.index())
        .whenCompleteAsync((index, error) -> configuring = 0, raft.getThreadContext());
  }

  @Override
  public CompletableFuture<ConfigureResponse> onConfigure(final ConfigureRequest request) {
    if (updateTermAndLeader(request.term(), request.leader())) {
      raft.transition(Role.FOLLOWER);
    }
    return super.onConfigure(request);
  }

  @Override
  public CompletableFuture<TransferResponse> onTransfer(final TransferRequest request) {
    logRequest(request);

    if (!raft.getCluster().isMember(request.member())
        || raft.getCluster().getMember(request.member()).getType() != RaftMember.Type.ACTIVE) {
      return CompletableFuture.completedFuture(
          logResponse(
              TransferResponse.builder()
                  .withStatus(RaftResponse.Status.ERROR)
                  .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                  .build()));
    }

    final CompletableFuture<TransferResponse> future = new CompletableFuture<>();
    appender
        .appendEntries(raft.getLog().getLastIndex())
        .whenComplete(
            (result, error) -> {
              if (isRunning()) {
                if (error == null) {
                  log.info("Transferring leadership to {}", request.member());
                  raft.transition(RaftServer.Role.FOLLOWER);
                  future.complete(
                      logResponse(
                          TransferResponse.builder().withStatus(RaftResponse.Status.OK).build()));
                } else if (error instanceof CompletionException
                    && error.getCause() instanceof RaftException) {
                  future.complete(
                      logResponse(
                          TransferResponse.builder()
                              .withStatus(RaftResponse.Status.ERROR)
                              .withError(
                                  ((RaftException) error.getCause()).getType(), error.getMessage())
                              .build()));
                } else if (error instanceof RaftException) {
                  future.complete(
                      logResponse(
                          TransferResponse.builder()
                              .withStatus(RaftResponse.Status.ERROR)
                              .withError(((RaftException) error).getType(), error.getMessage())
                              .build()));
                } else {
                  future.complete(
                      logResponse(
                          TransferResponse.builder()
                              .withStatus(RaftResponse.Status.ERROR)
                              .withError(RaftError.Type.PROTOCOL_ERROR, error.getMessage())
                              .build()));
                }
              } else {
                future.complete(
                    logResponse(
                        TransferResponse.builder()
                            .withStatus(RaftResponse.Status.ERROR)
                            .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                            .build()));
              }
            });
    return future;
  }

  @Override
  public CompletableFuture<LeadershipTransferInitiateResponse> onLeadershipTransferInitiate(
      final LeadershipTransferInitiateRequest request) {
    raft.checkThread();
    logRequest(request);
    return CompletableFuture.completedFuture(
        logResponse(leadershipTransferRunner.handleInitiate(request)));
  }

  @Override
  public CompletableFuture<AppendResponse> onAppend(final InternalAppendRequest request) {
    raft.checkThread();
    if (updateTermAndLeader(request.term(), request.leader())) {
      final CompletableFuture<AppendResponse> future = super.onAppend(request);
      raft.transition(RaftServer.Role.FOLLOWER);
      return future;
    } else if (request.term() < raft.getTerm()) {
      logRequest(request);
      return CompletableFuture.completedFuture(
          logResponse(
              AppendResponse.builder()
                  .withStatus(RaftResponse.Status.OK)
                  .withTerm(raft.getTerm())
                  .withSucceeded(false)
                  .withLastLogIndex(raft.getLog().getLastIndex())
                  .withLastSnapshotIndex(raft.getCurrentSnapshotIndex())
                  .withConfigurationIndex(raft.getCurrentConfigurationIndex())
                  .build()));
    } else {
      raft.setLeader(request.leader());
      raft.transition(RaftServer.Role.FOLLOWER);
      return super.onAppend(request);
    }
  }

  @Override
  public CompletableFuture<VoteResponse> onVote(final VoteRequest request) {
    if (updateTermAndLeader(request.term(), null)) {
      log.info("Received greater term from {}", request.candidate());
      raft.transition(RaftServer.Role.FOLLOWER);
      return super.onVote(request);
    } else {
      logRequest(request);
      return CompletableFuture.completedFuture(
          logResponse(
              VoteResponse.builder()
                  .withStatus(RaftResponse.Status.OK)
                  .withTerm(raft.getTerm())
                  .withVoted(false)
                  .build()));
    }
  }

  private IndexedRaftLogEntry appendEntry(final RaftLogEntry entry) {
    try {
      return appendWithRetry(entry);
    } catch (final Exception e) {
      log.error("Failed to append to local log, stepping down", e);
      raft.transition(Role.FOLLOWER);
      throw e;
    }
  }

  private IndexedRaftLogEntry appendWithRetry(final RaftLogEntry entry) {
    if (isPausedForTransfer()) {
      // Safety backstop only - nothing should be attempting to append while we're in a paused state
      throw new IllegalStateException(
          "Cannot append to the log while the partition is paused for a leadership transfer");
    }

    int retries = 0;

    RuntimeException lastError = null;
    // we retry in a blocking fashion to avoid interleaving append requests; this however blocks the
    // raft thread.
    while (retries <= MAX_APPEND_ATTEMPTS) {
      try {
        return append(entry);
      } catch (final JournalException.OutOfDiskSpace e) {
        // ignore the replication threshold in order to free as much data as possible
        if (!raft.getLogCompactor().compactIgnoringReplicationThreshold()) {
          // no reason to retry if we failed to delete any data
          throw e;
        }

        lastError = e;
        retries++;

        log.warn(
            "Out of disk space while appending entry {}, compacted and retrying... (try {} out of {})",
            entry,
            retries,
            MAX_APPEND_ATTEMPTS,
            e);
      } catch (final JournalException
          | UncheckedIOException e) { // JournalException will wrap most IOException
        lastError = e;

        retries++;
        log.warn(
            "Error on appending entry {}, retrying... (try {} out of {})",
            entry,
            retries,
            MAX_APPEND_ATTEMPTS,
            e);
      }
    }

    log.warn("Failed to append to local log after {} retries", retries, lastError);
    throw lastError;
  }

  private IndexedRaftLogEntry append(final RaftLogEntry entry) {
    final var indexedEntry = raft.getLog().append(entry);
    raft.getReplicationMetrics().setAppendIndex(indexedEntry.index());
    log.trace("Appended {}", indexedEntry);
    final int entryBytes = indexedEntry.size();
    raft.getCluster()
        .getReplicationTargets()
        .forEach(member -> member.recordAppendedBytes(entryBytes));
    appender.observeNonCommittedEntries(raft.getCommitIndex());
    return indexedEntry;
  }

  @Override
  public void appendEntry(final ApplicationEntry entry, final AppendListener appendListener) {
    raft.getThreadContext().execute(() -> safeAppendEntry(entry, appendListener));
  }

  @Override
  public void appendEntry(
      final long lowestPosition,
      final long highestPosition,
      final ByteBuffer data,
      final AppendListener appendListener) {
    raft.getThreadContext()
        .execute(
            () ->
                safeAppendEntry(
                    new SerializedApplicationEntry(lowestPosition, highestPosition, data),
                    appendListener));
  }

  @Override
  public void appendEntry(
      final long lowestPosition,
      final long highestPosition,
      final BufferWriter data,
      final AppendListener appendListener) {
    raft.getThreadContext()
        .execute(
            () ->
                safeAppendEntry(
                    new UnserializedApplicationEntry(lowestPosition, highestPosition, data),
                    appendListener));
  }

  private void safeAppendEntry(final ApplicationEntry entry, final AppendListener appendListener) {
    raft.checkThread();

    if (!isRunning()) {
      appendListener.onWriteError(
          new NoLeader("LeaderRole is closed and cannot be used as appender"));
      return;
    }

    // getAppender() can expose the role before the leadership notification. Do not allow a
    // write to occupy the slot reserved for the system partition's first configuration.
    if (raft.isSystemPartition() && commitInitialEntriesFuture.state() != Future.State.SUCCESS) {
      appendListener.onWriteError(new NoLeader("The system partition leader is not ready"));
      return;
    }

    final ValidationResult result = raft.getEntryValidator().validateEntry(lastZbEntry, entry);
    if (result.failed()) {
      appendListener.onWriteError(new IllegalStateException(result.errorMessage()));
      raft.transition(Role.FOLLOWER);
      return;
    }

    final IndexedRaftLogEntry indexed;
    try {
      indexed = appendEntry(new RaftLogEntry(raft.getTerm(), entry));
    } catch (final Exception e) {
      appendListener.onWriteError(Throwables.getRootCause(e));
      return;
    }

    if (indexed.isApplicationEntry()) {
      lastZbEntry = indexed.getApplicationEntry();
    }

    appendListener.onWrite(indexed);
    replicate(indexed, appendListener);
  }

  private void replicate(final IndexedRaftLogEntry indexed, final AppendListener appendListener) {
    raft.checkThread();
    final long entryIndex = indexed.index();
    final var appendEntriesFuture = appender.appendEntries(entryIndex);
    final var committedPosition =
        indexed.isApplicationEntry() ? indexed.getApplicationEntry().highestPosition() : -1;

    if (indexed.isApplicationEntry()) {
      // We have some services which are waiting for the application records, especially position
      // to be committed. This is our glue code to notify them, instead of
      // passing the complete object (IndexedRaftLogEntry) threw the listeners and
      // keep them in heap until they are committed. This had the risk of going out of OOM
      // if records can't be committed, see https://github.com/camunda/camunda/issues/14275
      appendEntriesFuture.whenCompleteAsync(
          (commitIndex, commitError) -> {
            if (isRunning() && commitError == null) {
              raft.notifyApplicationEntryCommittedPositionListeners(committedPosition);
            }
          },
          raft.getThreadContext());
    }

    appendEntriesFuture.whenCompleteAsync(
        (commitIndex, commitError) -> {

          // have the state machine apply the index which should do nothing but ensures it keeps
          // up to date with the latest entries, so it can handle configuration and initial
          // entries properly on fail over
          if (commitError == null) {
            if (isRunning()) {
              appendListener.onCommit(commitIndex, committedPosition);
            }
          } else {
            long index = -1L;
            if (commitError instanceof final AppendFailureException appendFailureException) {
              index = appendFailureException.getIndex();
            }
            appendListener.onCommitError(index, commitError);
            // replicating the entry will be retried on the next append request
            // commitIndex is always null here, because the future completed with an error
            log.warn("Failed to replicate entry: {}", entryIndex, commitError);
          }
        },
        raft.getThreadContext());
  }

  public synchronized void onInitialEntriesCommitted(final Runnable runnable) {
    commitInitialEntriesFuture.whenComplete(
        (v, error) -> {
          if (error == null) {
            runnable.run();
          }
        });
  }

  /**
   * Thrown by {@link #pauseForTransfer(Duration, long)} when a Raft configuration change is in
   * progress.
   */
  public static final class ConfigurationChangeInProgressException extends RuntimeException {
    public ConfigurationChangeInProgressException(final String message) {
      super(message);
    }
  }
}
