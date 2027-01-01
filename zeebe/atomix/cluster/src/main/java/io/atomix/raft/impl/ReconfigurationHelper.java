/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.MessagingException.NoRemoteHandler;
import io.atomix.cluster.messaging.MessagingException.NoSuchMemberException;
import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.RaftError;
import io.atomix.raft.RaftException.ProtocolException;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext.State;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.LeaveRequest;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.utils.ForceConfigureQuorum;
import io.atomix.utils.concurrent.Scheduled;
import io.atomix.utils.concurrent.ThreadContext;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ReconfigurationHelper {
  private static final Logger LOGGER = LoggerFactory.getLogger(ReconfigurationHelper.class);

  /**
   * The base of a forced target that is built from the own configuration. It is not 0, which is the
   * index of the bootstrap configuration.
   */
  private static final long FROM_OWN_CONFIGURATION = -1L;

  private final ThreadContext threadContext;
  private final RaftContext raftContext;

  public ReconfigurationHelper(final RaftContext raftContext) {
    threadContext = raftContext.getThreadContext();
    this.raftContext = raftContext;
  }

  public CompletableFuture<Void> join(final Type type, final Collection<MemberId> clusterMembers) {
    final var result = new CompletableFuture<Void>();
    if (type == Type.INACTIVE) {
      result.completeExceptionally(
          new IllegalArgumentException(
              "Cannot join cluster as %s, must join as %s, %s or %s"
                  .formatted(type, Type.PASSIVE, Type.PROMOTABLE, Type.ACTIVE)));
      return result;
    }
    threadContext.execute(
        () -> {
          // If the previous join was partially or fully completed, i.e. committed the first
          // configuration with joint consensus or committed the final configuration, then in the
          // next retry, this member can already start with that configuration. This is mainly
          // required if the member is joining a single member cluster, making the quorum 2 out of
          // 2. If this member did not re-start in the ACTIVE state when the other node has already
          // included it in the quorum, then the other member cannot become leader and continue the
          // reconfiguration step.
          try {
            raftContext.getCluster().start(0);
            // The reload from the log skips the committed entries that the stored one covers.
            raftContext.getCluster().reloadStoredConfiguration();
            raftContext.getCluster().reloadConfigurationFromLog();
            final var storedType = raftContext.getCluster().getLocalMember().getType();
            final var startType =
                switch (storedType) {
                  // No configuration at all: the member may replicate and catch up but must not
                  // enter the voting follower role, and it must not stay INACTIVE either, which
                  // accepts no appends and would prevent the join from completing, particularly
                  // when joining a single-member cluster where this new node is already required
                  // for quorum. ACTIVE joins keep starting as PASSIVE: starting them as PROMOTABLE
                  // would satisfy both constraints too, but would surface the PROMOTABLE role on
                  // the production one-shot join path before the dynamic-config orchestration
                  // adopts two-phase joins (#57392); the leader's configuration promotes them
                  // either way.
                  case INACTIVE -> type == Type.ACTIVE ? Type.PASSIVE : type;
                  // Never start above the requested type: non-voting members persist the leader's
                  // uncommitted tail, so the stored type may come from a configuration entry that a
                  // later leader has since truncated - a PROMOTABLE joiner must not enter the
                  // voting follower role on the strength of such an entry while the leader still
                  // counts it as non-voting.
                  default -> Collections.min(List.of(storedType, type));
                };
            raftContext.transition(startType);
            raftContext.getCluster().completeStart();
          } catch (final Exception e) {
            LOGGER.warn("Failed to join cluster, could not start from the stored state", e);
            result.completeExceptionally(e);
            return;
          }

          // We don't know if the latest configuration loaded from the log is valid. So we will
          // retry join any way.
          final var joining =
              new DefaultRaftMember(
                  raftContext.getCluster().getLocalMember().memberId(),
                  type,
                  Instant.now(),
                  raftContext.getLocalIncarnation());
          final var knownAssistingMembers =
              clusterMembers.stream()
                  .filter(memberId -> !memberId.equals(joining.memberId()))
                  .toList();
          if (knownAssistingMembers.isEmpty()) {
            result.completeExceptionally(
                new IllegalStateException(
                    "Cannot join cluster, because there are no other members in the cluster."));
            return;
          }
          final var assistingMembers = new LinkedBlockingQueue<>(knownAssistingMembers);
          final var deadline = Instant.now().plus(raftContext.getConfigurationChangeTimeout());
          threadContext.execute(
              () ->
                  joinWithRetry(
                      joining, knownAssistingMembers, assistingMembers, result, deadline));
        });
    return result;
  }

  /**
   * Repeatedly tries to join the cluster until it succeeds or the deadline passes. When sending a
   * join request to an assisting member fails because the member is currently not known, or it is
   * known but not ready to receive join request, try again with a different assisting member. Once
   * every known member failed, start over with all of them after a delay.
   *
   * <p>Retrying helps in cases where the cluster is in flux and not all members are online and
   * ready.
   *
   * @param joining the new member joining
   * @param knownAssistingMembers all members that can assist the join, used to refill the queue
   * @param assistingMembers a queue of members that we will send a join request to.
   * @param result a future to complete when joining succeeds or fails
   * @param deadline until when the join is retried
   */
  private void joinWithRetry(
      final RaftMember joining,
      final Collection<MemberId> knownAssistingMembers,
      final Queue<MemberId> assistingMembers,
      final CompletableFuture<Void> result,
      final Instant deadline) {

    final var receiver = assistingMembers.poll();
    if (receiver == null) {
      if (Instant.now().isBefore(deadline)) {
        // Don't fail while the deadline still has budget: the reasons a member fails to accept a
        // join request are transient, and there may be only a single assisting member - the
        // production shape when scaling a partition from one to two replicas - so a single
        // transport error can drain the queue within milliseconds. Refill it and start over after
        // a delay, giving the cluster time to make progress.
        LOGGER.debug(
            "Join request failed on all known members {}, retrying after {}",
            knownAssistingMembers,
            raftContext.getElectionTimeout());
        assistingMembers.addAll(knownAssistingMembers);
        threadContext.schedule(
            raftContext.getElectionTimeout(),
            () ->
                joinWithRetry(joining, knownAssistingMembers, assistingMembers, result, deadline));
        return;
      }
      result.completeExceptionally(
          new IllegalStateException(
              "Sent join request to all known members, but all failed. No more members left."));
      return;
    }
    final var request = JoinRequest.builder().withJoiningMember(joining).build();
    request.stampIncarnation(joining.incarnation());
    raftContext
        .getProtocol()
        .join(receiver, request)
        .whenCompleteAsync(
            (response, sendError) -> {
              final var error = raftContext.responseError(receiver, response, sendError);
              if (error != null) {
                final var cause = error.getCause();
                if (cause instanceof NoSuchMemberException
                    || cause instanceof NoRemoteHandler
                    || cause instanceof TimeoutException
                    || cause instanceof ConnectException) {
                  LOGGER.debug("Join request was not acknowledged, retrying", cause);
                  threadContext.execute(
                      () ->
                          joinWithRetry(
                              joining, knownAssistingMembers, assistingMembers, result, deadline));
                } else {
                  LOGGER.error("Join request failed with an unexpected error, not retrying", error);
                  result.completeExceptionally(error);
                }
              } else if (response.status() == Status.OK) {
                // The leader may have committed the configuration entry admitting this member
                // without this member's participation at all - e.g. a PROMOTABLE joiner is in no
                // quorum, so the old side of a joint configuration can commit on the strength of
                // the existing members alone. Wait for this node's own commit index to reach the
                // entry before declaring the join done: RaftContext#setCommitIndex clamps to what
                // this node has itself persisted, so reaching the index implies the entry is
                // already durable here too - exactly what a restart needs, see
                // RaftClusterContext#reloadConfigurationFromLog - and it recovers this join's
                // outcome instead of falling back to treating this node as a fresh, unconfigured
                // one. A crash before that needs no special handling: the join future then never
                // completes, so the caller retries it.
                LOGGER.debug(
                    "Join request accepted at index {}, waiting for the configuration entry to"
                        + " commit locally",
                    response.index());
                awaitLocalCommit(response.index(), result);
              } else if (response.error().type() == RaftError.Type.NO_LEADER
                  || response.error().type() == RaftError.Type.CONFIGURATION_ERROR) {
                if (Instant.now().isBefore(deadline)) {
                  LOGGER.debug(
                      "Join request failed, retrying after {}",
                      raftContext.getElectionTimeout(),
                      response.error().createException());
                  // The member is reachable but doesn't know a leader yet, or the leader cannot
                  // make configuration changes yet. Re-offer it so that, after falling over to the
                  // remaining members, it is retried once the cluster made progress. That progress
                  // may depend on this join attempt: while the join is in flight, this server is a
                  // passive member that answers polls and votes and accepts appends. For example,
                  // a leader that recovered an uncommitted joint configuration cannot commit its
                  // initialization entry - and thus rejects configuration changes - until the
                  // joining member acknowledged it.
                  assistingMembers.offer(receiver);
                  threadContext.schedule(
                      raftContext.getElectionTimeout(),
                      () ->
                          joinWithRetry(
                              joining, knownAssistingMembers, assistingMembers, result, deadline));
                } else {
                  LOGGER.error(
                      "Join request failed, not retrying because the join did not complete within {}",
                      raftContext.getConfigurationChangeTimeout(),
                      response.error().createException());
                  result.completeExceptionally(response.error().createException());
                }
              } else if (response.error().type() == RaftError.Type.UNAVAILABLE) {
                LOGGER.debug("Join request failed, retrying", response.error().createException());
                threadContext.execute(
                    () ->
                        joinWithRetry(
                            joining, knownAssistingMembers, assistingMembers, result, deadline));
              } else {
                final var errorAsException = response.error().createException();
                LOGGER.error("Join request rejected, not retrying", errorAsException);
                result.completeExceptionally(errorAsException);
              }
            },
            threadContext);
  }

  /**
   * Completes {@code result} once this node's own commit index reaches {@code index}, using {@link
   * RaftContext#addCommitListener} rather than polling. {@link RaftContext#setCommitIndex} clamps
   * to what this node has itself persisted, so waiting for the local commit index - not the
   * leader's - is what guarantees the entry is durable here too.
   *
   * <p>Fails only once a whole {@link RaftContext#getJoinCatchUpTimeout()} passes without this
   * node's commit index advancing, as the time to catch up grows with the leader's backlog.
   *
   * @param index the index of the configuration entry admitting this member
   * @param result the future to complete once the entry commits locally
   */
  private void awaitLocalCommit(final long index, final CompletableFuture<Void> result) {
    if (raftContext.getCommitIndex() >= index) {
      LOGGER.debug("Configuration entry at index {} is already committed locally", index);
      result.complete(null);
      return;
    }

    new LocalCommitWait(index, result).start();
  }

  public CompletableFuture<Void> leave() {
    final CompletableFuture<Void> future = new CompletableFuture<>();
    threadContext.execute(() -> leaveInternal(future));
    return future;
  }

  private void leaveInternal(final CompletableFuture<Void> future) {
    final var localMember = raftContext.getCluster().getLocalMember();
    final var leaving =
        new DefaultRaftMember(
            localMember.memberId(),
            localMember.getType(),
            localMember.getLastUpdated(),
            raftContext.getLocalIncarnation());
    final var receiver =
        Optional.ofNullable(raftContext.getLeader())
            .map(DefaultRaftMember::memberId)
            .or(
                () ->
                    raftContext.getCluster().getVotingMembers().stream()
                        .map(RaftMember::memberId)
                        .findAny())
            .orElse(null);
    if (receiver == null) {
      // The local member is the last voting member left but has not elected itself leader yet, as
      // when the second-to-last member just left. Fail with the same error a member without a
      // known leader would respond with so that the caller retries after the election. Throwing
      // here instead would crash the raft thread and permanently transition to inactive.
      future.completeExceptionally(
          new RaftError(
                  RaftError.Type.NO_LEADER,
                  "Cannot leave, no leader is known and there is no other voting member to receive the leave request. Retry after a leader is elected.")
              .createException());
      return;
    }
    raftContext
        .getProtocol()
        .leave(receiver, LeaveRequest.builder().withLeavingMember(leaving).build())
        .whenCompleteAsync(
            (response, error) -> {
              if (error != null) {
                future.completeExceptionally(error);
              } else if (response.status() == Status.OK) {
                future.complete(null);
                raftContext.updateState(State.LEFT);
              } else {
                future.completeExceptionally(response.error().createException());
              }
            },
            threadContext);
  }

  /**
   * Force configuration works as follows. Assume current members are 0,1,3,4, and we want to force
   * remove 2 and 3.
   *
   * <pre>
   *
   *   External                        Raft 0 (follower)                     Raft 1 (follower)             Raft 2/3
   *      |                                 |                                     |                        (Members to be removed)
   *      |    forceConfigure([0,1])        |                                     |                                    |
   *      |-------------------------------->|                                     |                                    |
   *      |                                 |                                     |                                    |
   *      |               Configuration={   |                                     |                                    |
   *      |                newMembers=[0,1],|                                     |                                    |
   *      |                oldMembers=[]    |                                     |                                    |
   *      |                force=TRUE       |                                     |                                    |
   *      |               Commit new config |   ForceConfigureRequest(newMembers) |                                    |
   *      |                                 |------------------------------------>|                                    |
   *      |                                 |               OK                    |Commit new Configuration            |
   *      |         OK                      |<------------------------------------|                                    |
   *      |<--------------------------------|                                     |        Poll/Vote/Append            |
   *      |                                 |                                     |<-----------------------------------|
   *      |                        election |             poll/vote               |----------------------------------->|
   *      |                        timeout  ------------------------------------->|     Reject because Force==TRUE     |
   *      |                                 |               OK                    |                                    |
   *      |                                 |<------------------------------------|                                    |
   *      |                    Become leader|                                     |                                    |
   *      |                                 |                                     |                                    |
   *      |             Append InitialEntry |                                     |                                    |
   *      |       Append ConfigurationEntry |                                     |                                    |
   *      |               Configuration={   |           AppendEntry               |                                    |
   *      |                newMembers=[0,1] |------------------------------------>|                                    |
   *      |                force=FALSE      |<------------------------------------|                                    |
   *      |               }                 |                                     |                                    |
   *      |                                 |------------------------------------>|                                    |
   *      |                                 |<------------------------------------|                                    |
   *      |                                 |                                     |                                    |
   *      |                Commit new config|            AppendEntry              |On commitIndex update               |
   *      |                                 |------------------------------------>|Commit new config                   |
   *      |                                 |                                     |                                    |
   *      |                                 |                                     |      Poll/Vote                     |
   *      |                                 |                                     |<-----------------------------------|
   *      |                                 |                                     |  Reject because log not uptodate   |
   *      |                                 |                                     |----------------------------------->|
   *      |                                 |                                     |                                    |
   * </pre>
   */
  public CompletableFuture<Void> forceConfigure(final Map<MemberId, Type> newMembersIds) {
    final CompletableFuture<Void> future = new CompletableFuture<>();

    threadContext.execute(
        () -> {
          // Retained members keep their incarnation, the fence list and the membership version
          // that this member knows; unknown members get incarnation 0.
          final var current = raftContext.getCluster().getConfiguration();
          triggerForceConfigure(
              newMembersIds.entrySet().stream()
                  .<RaftMember>map(
                      entry ->
                          new DefaultRaftMember(
                              entry.getKey(),
                              entry.getValue(),
                              Instant.now(),
                              current == null ? 0L : current.incarnationOf(entry.getKey())))
                  .collect(Collectors.toSet()),
              current == null ? List.of() : current.fenced(),
              current == null ? 0L : current.membershipVersion(),
              FROM_OWN_CONFIGURATION,
              future);
        });
    return future;
  }

  /**
   * Forces the configuration to the given members, with their incarnations, the fence list and the
   * membership version. See {@link #forceConfigure(Map)}. The forced configuration comes after the
   * configuration that the target was built from and after the own one, which can be older. A
   * negative {@code basedOnConfigurationIndex} (-1) builds the target from the own configuration; 0
   * is the index of the bootstrap configuration.
   */
  public CompletableFuture<Void> forceConfigure(
      final Collection<RaftMember> members,
      final Collection<FencedMember> fenced,
      final long membershipVersion,
      final long basedOnConfigurationIndex) {
    final CompletableFuture<Void> future = new CompletableFuture<>();
    // A member is mutable: copy what it is now, as the task runs later
    final Set<RaftMember> newMembers =
        members.stream()
            .<RaftMember>map(
                member ->
                    new DefaultRaftMember(
                        member.memberId(),
                        member.getType(),
                        member.getLastUpdated(),
                        member.incarnation()))
            .collect(Collectors.toSet());
    final List<FencedMember> newFenced = List.copyOf(fenced);
    if (raftContext.isSystemPartition() && newMembers.size() != members.size()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("Duplicate member in forced configuration"));
    }
    threadContext.execute(
        () ->
            triggerForceConfigure(
                newMembers, newFenced, membershipVersion, basedOnConfigurationIndex, future));
    return future;
  }

  private void triggerForceConfigure(
      final Set<RaftMember> newMembers,
      final Collection<FencedMember> fenced,
      final long membershipVersion,
      final long basedOnConfigurationIndex,
      final CompletableFuture<Void> future) {
    final var currentConfiguration = raftContext.getCluster().getConfiguration();
    final boolean systemPartition = raftContext.isSystemPartition();
    if (raftContext.isFenced()) {
      // a fenced member is inactive for good, its fence may not be in its configuration
      future.completeExceptionally(
          new IllegalStateException("Cannot force a configuration, as this member is fenced"));
      return;
    }
    if (systemPartition) {
      if (raftContext.getTerm() < 1) {
        // the request carries the term, which must be positive: refuse before changing anything
        future.completeExceptionally(
            new IllegalStateException("Cannot force a configuration before the member has a term"));
        return;
      }
      final var localId = raftContext.getCluster().getLocalMember().memberId();
      if (newMembers.stream().noneMatch(member -> member.memberId().equals(localId))) {
        // the receivers reject requests of a member outside the forced configuration, so a
        // retry of this change could never complete
        future.completeExceptionally(
            new IllegalStateException(
                "Cannot force a configuration without the member %s that forces it"
                    .formatted(localId)));
        return;
      }
      // also for a passive caller, which the receivers do not check: with another incarnation or
      // its own one fenced, it could neither catch up nor retry the change
      final var incarnation = raftContext.getLocalIncarnation();
      if (newMembers.stream()
              .anyMatch(
                  member ->
                      member.memberId().equals(localId) && member.incarnation() != incarnation)
          || fenced.contains(new FencedMember(localId, incarnation))
          // also a fence that is not committed yet, which the merged fences would carry over
          || raftContext.getCluster().isFenced(localId, incarnation)) {
        future.completeExceptionally(
            new IllegalStateException(
                "Cannot force a configuration that names another incarnation of the member %s that forces it, or fences it"
                    .formatted(localId)));
        return;
      }
      final var rejection =
          validateForcedTarget(raftContext, newMembers, fenced, membershipVersion);
      if (rejection != null) {
        future.completeExceptionally(new IllegalStateException(rejection));
        return;
      }
      // a target built from a configuration older than the own one is answered as the receivers
      // answer a delayed request, so that it cannot replace a newer configuration with its version
      final var delayed =
          basedOnConfigurationIndex >= 0
              ? answerToDelayedForcedChange(
                  raftContext, newMembers, fenced, membershipVersion, basedOnConfigurationIndex + 1)
              : null;
      if (delayed != null) {
        if (delayed.status() == Status.OK) {
          future.complete(null);
        } else {
          future.completeExceptionally(new IllegalStateException(delayed.error().message()));
        }
        return;
      }
    }

    if (currentConfiguration == null || !currentConfiguration.force()) {
      // No need to overwrite if it is already in force configure and this is a retry
      if (raftContext.getRaftRole().role() == Role.LEADER) {
        // Optimization: If the current configuration is already the same as new forced, we
        // can skip reconfiguring. It is most likely a retry of a previous force request,
        // which was interpreted as failure because of a request timeout.
        raftContext.transition(Role.FOLLOWER);
      }

      LOGGER.info(
          "Current configuration is '{}'. Forcing configuration with members '{}'",
          currentConfiguration,
          newMembers);
      final var newConfiguration =
          new Configuration(
              Math.max(raftContext.getCurrentConfigurationIndex(), basedOnConfigurationIndex) + 1,
              raftContext.getTerm(),
              Instant.now().toEpochMilli(),
              newMembers,
              Set.of(),
              true,
              systemPartition ? withFencesOf(currentConfiguration, fenced) : fenced,
              membershipVersion);

      raftContext.getCluster().configure(newConfiguration);
    } else if (!sameTarget(
        currentConfiguration, newMembers, fenced, membershipVersion, systemPartition)) {
      // This is not expected. When force configuration is retried, we expect that they are
      // retried with the same state. If this is not the case, it is likely that there are two
      // force configuration requested at the same time.
      // Reject the request. There is possibly no way out to recover from this.
      future.completeExceptionally(
          new IllegalStateException(
              String.format(
                  "Expected to force configure with members '%s', fenced members '%s' and membership version %d, but the member is already in force configuration with members '%s', fenced members '%s' and membership version %d",
                  newMembers,
                  fenced,
                  membershipVersion,
                  currentConfiguration.allMembers(),
                  currentConfiguration.fenced(),
                  currentConfiguration.membershipVersion())));
      return;
    }

    sendForceConfigureRequestToAllMembers(future);
  }

  private void sendForceConfigureRequestToAllMembers(final CompletableFuture<Void> future) {
    final Configuration configuration = raftContext.getCluster().getConfiguration();
    final var otherMembers =
        configuration.newMembers().stream()
            .map(RaftMember::memberId)
            .filter(m -> !m.equals(raftContext.getCluster().getLocalMember().memberId()))
            .collect(Collectors.toSet());

    if (otherMembers.isEmpty()) {
      future.complete(null);
      return;
    }

    // The forced change of the system partition needs the voters of the new configuration, as they
    // are the ones that elect the leader. A passive member that is down must not stop a recovery,
    // so it gets the request, and its answer is not waited for.
    final var requiredMembers =
        raftContext.isSystemPartition()
            ? configuration.newMembers().stream()
                .filter(member -> member.getType() == Type.ACTIVE)
                .map(RaftMember::memberId)
                .filter(otherMembers::contains)
                .collect(Collectors.toSet())
            : otherMembers;

    final var quorum =
        new ForceConfigureQuorum(
            success -> {
              if (Boolean.TRUE.equals(success)) {
                future.complete(null);
              } else {
                future.completeExceptionally(
                    new ProtocolException(
                        "Failed to force configure because not all members acknowledged the request."));
              }
            },
            requiredMembers);

    final var request =
        ForceConfigureRequest.builder()
            .withTerm(configuration.term())
            .withIndex(configuration.index())
            .withTime(configuration.time())
            // Beware that using ImmutableCollections can break Kryo serialization
            .withNewMembers(new HashSet<>(configuration.newMembers()))
            .withFenced(configuration.fenced())
            .withMembershipVersion(configuration.membershipVersion())
            .from(raftContext.getCluster().getLocalMember().memberId())
            .build();

    request.stampIncarnation(raftContext.getLocalIncarnation());
    otherMembers.forEach(memberId -> sendForceConfigurationRequest(memberId, request, quorum));
    quorum.start();
  }

  /**
   * The fence entries of the current configuration and of the target. A forced change adds fence
   * entries and never removes one.
   */
  public static Collection<FencedMember> withFencesOf(
      final Configuration current, final Collection<FencedMember> target) {
    final var merged = new LinkedHashSet<FencedMember>();
    if (current != null) {
      merged.addAll(current.fenced());
    }
    merged.addAll(target);
    return new ArrayList<>(merged);
  }

  /**
   * Whether the forced configuration that a member already has is the target of a retry: a retry is
   * only reported as done when what it asked for is installed. A data partition compares the
   * membership as {@link Configuration#hasMembership} does. The system partition compares the new
   * members, and the configuration may hold more fence entries than the target, as a forced change
   * keeps the fence entries that it had.
   */
  public static boolean sameTarget(
      final Configuration current,
      final Collection<RaftMember> target,
      final Collection<FencedMember> targetFenced,
      final long targetMembershipVersion,
      final boolean systemPartition) {
    if (!systemPartition) {
      return current.hasMembership(target, targetFenced, targetMembershipVersion);
    }
    return current.hasMembership(target, current.fenced(), targetMembershipVersion)
        && current.fenced().containsAll(targetFenced);
  }

  /**
   * The normal exit from a forced configuration of the system partition keeps its membership
   * version and comes after it: a forced change with that version and an index that is not newer is
   * a delayed one, which must not replace the configuration that left it. The exit is acknowledged
   * only once it is committed: a configuration that a leader sent ahead of its entry is not stored,
   * and a restart would restore the configuration from before the forced change. Nor is it answered
   * in a joint phase, whose members of both sides can match a target that the change does not end
   * with.
   *
   * @param index the index of the forced configuration, or the one that it would get from the
   *     configuration that its target was built from
   * @return the answer to a delayed change, or null if the change is not a delayed one
   */
  public static ForceConfigureResponse answerToDelayedForcedChange(
      final RaftContext raft,
      final Collection<RaftMember> members,
      final Collection<FencedMember> fenced,
      final long membershipVersion,
      final long index) {
    final var current = raft.getCluster().getConfiguration();
    if (!raft.isSystemPartition()
        || current == null
        || current.force()
        || current.membershipVersion() != membershipVersion
        || index > current.index()) {
      return null;
    }
    final var version = Long.toUnsignedString(membershipVersion);
    if (!raft.getCluster().isConfigurationCommitted() || current.requiresJointConsensus()) {
      return ForceConfigureResponse.builder()
          .withStatus(Status.ERROR)
          .withError(
              RaftError.Type.UNAVAILABLE,
              "Cannot answer the forced change to membership version %s yet, as the configuration that left it is not committed or still in its joint phase"
                  .formatted(version))
          .build();
    }
    if (!sameTarget(current, members, fenced, membershipVersion, true)) {
      return ForceConfigureResponse.builder()
          .withStatus(Status.ERROR)
          .withError(
              RaftError.Type.CONFIGURATION_ERROR,
              "Cannot force membership version %s, which the configuration already has with other members or fences"
                  .formatted(version))
          .build();
    }
    LOGGER.debug(
        "Acknowledging the forced change to membership version {} without reinstalling it, as it has been left",
        version);
    return ForceConfigureResponse.builder()
        .withStatus(Status.OK)
        .withIndex(current.index())
        .withTerm(raft.getTerm())
        .build();
  }

  /** Validate before stepping down or persisting the target, on the caller and every receiver. */
  static String validateForcedTarget(
      final RaftContext raft,
      final Collection<RaftMember> members,
      final Collection<FencedMember> fenced,
      final long version) {
    final var cluster = raft.getCluster();
    final var current = cluster.getConfiguration();
    if (current != null
        && current.force()
        && !sameTarget(current, members, fenced, version, true)) {
      return "A different forced configuration is already in progress: requested members '%s', fenced members '%s' and membership version %s, but installed members '%s', fenced members '%s' and membership version %s"
          .formatted(
              members,
              fenced,
              Long.toUnsignedString(version),
              current.allMembers(),
              current.fenced(),
              Long.toUnsignedString(current.membershipVersion()));
    }
    // the version is an unsigned 64 bit integer in the log format
    if (current != null && Long.compareUnsigned(version, current.membershipVersion()) < 0) {
      return "Cannot force an older membership version %s over %s"
          .formatted(
              Long.toUnsignedString(version), Long.toUnsignedString(current.membershipVersion()));
    }
    final var localId = cluster.getLocalMember().memberId();
    if (cluster.isAwaitingConfiguration()
        && members.stream()
            .anyMatch(
                member ->
                    member.memberId().equals(localId)
                        && member.getType().ordinal() > Type.PASSIVE.ordinal())) {
      return "Cannot force member %s, which started without data, to be more than passive"
          .formatted(localId);
    }
    boolean hasVoter = false;
    for (final var member : members) {
      if (member.getType() != Type.ACTIVE) {
        continue;
      }
      hasVoter = true;
      final var id = member.memberId();
      final var incarnation = member.incarnation();
      if (id.equals(localId) && incarnation != raft.getLocalIncarnation()) {
        return "Cannot force a configuration with another incarnation of voter " + id;
      }
      if (cluster.isFenced(id, incarnation) || fenced.contains(new FencedMember(id, incarnation))) {
        return "Cannot force a fenced voter %s with incarnation %d".formatted(id, incarnation);
      }
    }
    return hasVoter ? null : "A forced configuration must have at least one voter";
  }

  private void sendForceConfigurationRequest(
      final MemberId memberId,
      final ForceConfigureRequest request,
      final ForceConfigureQuorum quorum) {
    LOGGER.trace("Sending '{}' request to member '{}'", request, memberId);

    raftContext
        .getProtocol()
        .forceConfigure(memberId, request)
        .whenCompleteAsync(
            (response, received) -> {
              // only the incarnation that the configuration has counts for the member
              final var error = raftContext.responseError(memberId, response, received);
              if (error != null) {
                LOGGER.warn(
                    "Failed to send force configure request to member '{}'", memberId, error);
                quorum.fail(memberId);
              } else if (response.status() == Status.OK) {
                LOGGER.debug("Successfully sent force configure request to member '{}'", memberId);
                quorum.succeed(memberId);
              } else {
                LOGGER.warn(
                    "Failed to send force configure request to member '{}': {}",
                    memberId,
                    response.error());
                quorum.fail(memberId);
              }
            },
            threadContext);
  }

  /** Attempts to become the leader. */
  public CompletableFuture<Void> anoint() {
    if (raftContext.getRaftRole().role() == Role.LEADER) {
      return CompletableFuture.completedFuture(null);
    }

    final CompletableFuture<Void> future = new CompletableFuture<>();
    threadContext.execute(() -> anointInternal(future));
    return future;
  }

  private void anointInternal(final CompletableFuture<Void> future) {
    // Only an active member can become a candidate: a passive member has no vote and keeps no
    // election timer, so it must not take leadership by itself either.
    final var localType = raftContext.getCluster().getLocalMember().getType();
    if (localType != RaftMember.Type.ACTIVE) {
      future.completeExceptionally(
          new IllegalStateException(
              "Expected to anoint an ACTIVE member, but the local member is %s"
                  .formatted(localType)));
      return;
    }

    if (raftContext.isCampaigningDisallowed()) {
      future.completeExceptionally(
          new ProtocolException("This node may not campaign for leadership"));
      return;
    }

    // Register a leader election listener to wait for the election of this node.
    final Consumer<RaftMember> electionListener =
        new Consumer<>() {
          @Override
          public void accept(final RaftMember member) {
            if (member.memberId().equals(raftContext.getCluster().getLocalMember().memberId())) {
              future.complete(null);
            } else {
              future.completeExceptionally(new ProtocolException("Failed to transfer leadership"));
            }
            raftContext.removeLeaderElectionListener(this);
          }
        };
    raftContext.addLeaderElectionListener(electionListener);

    // If a leader already exists, request a leadership transfer from it. Otherwise,
    // transition to the candidate
    // state and attempt to get elected.
    final RaftMember member = raftContext.getCluster().getLocalMember();
    final RaftMember leader = raftContext.getLeader();
    if (leader != null) {
      raftContext
          .getProtocol()
          .transfer(
              leader.memberId(), TransferRequest.builder().withMember(member.memberId()).build())
          .whenCompleteAsync(
              (response, error) -> {
                if (error != null) {
                  future.completeExceptionally(error);
                } else if (response.status() == Status.ERROR) {
                  future.completeExceptionally(response.error().createException());
                } else if (raftContext.getCluster().getLocalMember().getType()
                    != RaftMember.Type.ACTIVE) {
                  // demoted while the transfer was in flight: it must not campaign anymore
                  raftContext.removeLeaderElectionListener(electionListener);
                  future.completeExceptionally(
                      new IllegalStateException(
                          "Expected to anoint an ACTIVE member, but the local member was demoted"));
                } else if (raftContext.isCampaigningDisallowed()) {
                  // disallowed while the transfer was in flight: it must not campaign anymore
                  raftContext.removeLeaderElectionListener(electionListener);
                  future.completeExceptionally(
                      new ProtocolException("This node may not campaign for leadership"));
                } else {
                  raftContext.transition(Role.CANDIDATE);
                }
              },
              threadContext);
    } else {
      raftContext.transition(Role.CANDIDATE);
    }
  }

  /** Waits for this node's commit index to reach {@link #index}, failing if it stops advancing. */
  private final class LocalCommitWait implements RaftCommitListener {
    private final long index;
    private final CompletableFuture<Void> result;
    private long lastAdvanceNanos;
    private Scheduled progressCheck;

    private LocalCommitWait(final long index, final CompletableFuture<Void> result) {
      this.index = index;
      this.result = result;
    }

    private void start() {
      lastAdvanceNanos = System.nanoTime();
      progressCheck = threadContext.schedule(raftContext.getJoinCatchUpTimeout(), this::check);
      raftContext.addCommitListener(this);
    }

    @Override
    public void onCommit(final long committedIndex) {
      if (committedIndex < index) {
        lastAdvanceNanos = System.nanoTime();
        return;
      }
      raftContext.removeCommitListener(this);
      progressCheck.cancel();
      LOGGER.debug("Configuration entry at index {} committed locally", index);
      result.complete(null);
    }

    private void check() {
      if (result.isDone()) {
        return;
      }

      final long commitIndex = raftContext.getCommitIndex();
      final var idle = Duration.ofNanos(System.nanoTime() - lastAdvanceNanos);
      final var remaining = raftContext.getJoinCatchUpTimeout().minus(idle);
      if (remaining.isPositive()) {
        LOGGER.debug(
            "Still catching up to configuration entry at index {}, commit index is {}",
            index,
            commitIndex);
        progressCheck = threadContext.schedule(remaining, this::check);
        return;
      }

      raftContext.removeCommitListener(this);
      result.completeExceptionally(
          new TimeoutException(
              ("Join request was accepted at index %d, but this member's commit index did not"
                      + " advance from %d within the join catch-up timeout of %s")
                  .formatted(index, commitIndex, raftContext.getJoinCatchUpTimeout())));
    }
  }
}
