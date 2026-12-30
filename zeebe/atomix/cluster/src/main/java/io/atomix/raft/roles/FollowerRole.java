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

import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEventListener;
import io.atomix.cluster.MemberId;
import io.atomix.raft.ElectionTimer;
import io.atomix.raft.ElectionTimerFactory;
import io.atomix.raft.RaftError;
import io.atomix.raft.RaftServer;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.InstallResponse;
import io.atomix.raft.protocol.InternalAppendRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.PollResponse;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.TimeoutNowRequest;
import io.atomix.raft.protocol.TimeoutNowResponse;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.protocol.VoteResponse;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.utils.VoteQuorum;
import io.atomix.raft.utils.VoteQuorum.VoteErrorStatus;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.event.Level;

/** Follower state. */
public final class FollowerRole extends ActiveRole {

  private final ElectionTimer electionTimer;
  private final ClusterMembershipEventListener clusterListener = this::handleClusterEvent;

  public FollowerRole(final RaftContext context, final ElectionTimerFactory electionTimerFactory) {
    super(context);
    electionTimer = electionTimerFactory.create(this::schedulePollRequests, log);
  }

  public ElectionTimer getElectionTimer() {
    return electionTimer;
  }

  @Override
  public synchronized CompletableFuture<RaftRole> start() {
    raft.getMembershipService().addListener(clusterListener);

    // Only skip the election timeout at startup. A higher-term leader that made us step down
    // may still be passive or absent in our local configuration.
    if (!raft.getCluster().isStarted()
        && raft.getCluster().isSingleMemberCluster()
        && !raft.isCampaigningDisallowed()) {
      log.info("Single member cluster. Transitioning directly to candidate.");
      raft.transition(RaftServer.Role.CANDIDATE);
      return CompletableFuture.completedFuture(this);
    }

    return super.start().thenRun(electionTimer::reset).thenApply(v -> this);
  }

  @Override
  public synchronized CompletableFuture<Void> stop() {
    raft.getMembershipService().removeListener(clusterListener);
    electionTimer.cancel();

    return super.stop();
  }

  @Override
  public RaftServer.Role role() {
    return RaftServer.Role.FOLLOWER;
  }

  @Override
  public CompletableFuture<InstallResponse> onInstall(final InstallRequest request) {
    final CompletableFuture<InstallResponse> future = super.onInstall(request);
    // A stale configuration can leave the sender unknown even after accepting its higher term.
    // Count actual snapshot traffic, not rejected or unnecessary chunks, as contact in that term.
    if (raft.getLeader() == null && request.currentTerm() == raft.getTerm()) {
      return future.thenApply(
          response -> {
            if (response.status() == RaftResponse.Status.OK && !response.snapshotNotNeeded()) {
              onHeartbeatFromLeader();
            }
            return response;
          });
    }
    if (isRequestFromCurrentLeader(request.currentTerm(), request.leader())) {
      onHeartbeatFromLeader();
    }
    return future;
  }

  /** Handles a cluster event. */
  private void handleClusterEvent(final ClusterMembershipEvent event) {
    raft.getThreadContext()
        .execute(
            () -> {
              final RaftMember leader = raft.getLeader();
              if (leader != null
                  && event.type() == ClusterMembershipEvent.Type.MEMBER_REMOVED
                  && event.subject().id().equals(leader.memberId())) {
                log.info(
                    "Known leader {} was removed from cluster, sending poll requests",
                    leader.memberId());
                raft.setLeader(null);
                sendPollRequests();
              }
            });
  }

  /**
   * Polls all members of the cluster to determine whether this member should transition to the
   * CANDIDATE state.
   */
  private void sendPollRequests() {
    if (raft.isCampaigningDisallowed()) {
      log.debug("Not polling for an election, this node may not campaign");
      return;
    }

    // Create a quorum that will track the number of nodes that have responded to the poll request.
    final var complete = new AtomicBoolean();
    final var configuration = raft.getCluster().getConfiguration();
    final var votingMembers = raft.getCluster().getVotingMembers();

    // If there are no other members in the cluster, immediately transition to leader.
    if (votingMembers.isEmpty()) {
      log.info("Transitioning to candidate as there are no known other active members");
      raft.transition(RaftServer.Role.CANDIDATE);
      return;
    }

    log.info("Sending poll requests to all active members: {}", votingMembers);

    final var quorum =
        raft.getCluster()
            .getVoteQuorum(
                elected -> {
                  // If a majority of the cluster indicated they would vote for us then transition
                  // to
                  // candidate.
                  complete.set(true);
                  if (raft.getLeader() == null && elected && !raft.isCampaigningDisallowed()) {
                    raft.transition(RaftServer.Role.CANDIDATE);
                  } else {
                    electionTimer.reset();
                  }
                });

    // First, load the last log entry to get its term. We load the entry
    // by its index since the index is required by the protocol.
    final IndexedRaftLogEntry lastEntry = raft.getLog().getLastEntry();

    final long lastTerm;
    if (lastEntry != null) {
      lastTerm = lastEntry.term();
    } else {
      lastTerm = 0;
    }

    // Once we got the last log term, iterate through each current member
    // of the cluster and vote each member for a vote.
    for (final RaftMember member : votingMembers) {
      log.debug("Polling {} for next term {}", member, raft.getTerm() + 1);
      final var request =
          PollRequest.builder()
              .withTerm(raft.getTerm())
              .withCandidate(raft.getCluster().getLocalMember().memberId())
              .withLastLogIndex(lastEntry != null ? lastEntry.index() : 0)
              .withLastLogTerm(lastTerm)
              .build();
      raft.getProtocol()
          .poll(member.memberId(), request)
          .whenCompleteAsync(
              (response, sendError) -> {
                final var error =
                    raft.responseError(member.memberId(), configuration, response, sendError);
                if (isRunning()
                    && raft.isTermOfUnchangedVoter(
                        error, member.memberId(), configuration, response)
                    && response.term() > raft.getTerm()) {
                  raft.setTerm(response.term());
                }
                handlePollResponse(complete, quorum, member, response, error);
              },
              raft.getThreadContext());
    }
  }

  @Override
  public CompletableFuture<ConfigureResponse> onConfigure(final ConfigureRequest request) {
    final CompletableFuture<ConfigureResponse> future = super.onConfigure(request);
    if (isRequestFromCurrentLeader(request.term(), request.leader())) {
      onHeartbeatFromLeader();
    }
    return future;
  }

  @Override
  public CompletableFuture<AppendResponse> onAppend(final InternalAppendRequest request) {
    final CompletableFuture<AppendResponse> future = super.onAppend(request);
    if (isRequestFromCurrentLeader(request.term(), request.leader())) {
      onHeartbeatFromLeader();
    }
    return future;
  }

  @Override
  public CompletableFuture<TimeoutNowResponse> onTimeoutNow(final TimeoutNowRequest request) {
    logRequest(request);

    final var future = new CompletableFuture<TimeoutNowResponse>();
    raft.getThreadContext()
        .execute(
            () -> {
              if (!isRunning()
                  || raft.isCampaigningDisallowed()
                  || !isTimeoutNowFromCurrentLeader(request.term(), request.leader())) {
                future.complete(
                    logResponse(
                        TimeoutNowResponse.builder()
                            .withStatus(RaftResponse.Status.ERROR)
                            .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                            .build()));
                return;
              }

              log.info(
                  "Received TimeoutNow from leader {} in term {}, starting election immediately",
                  request.leader(),
                  request.term());

              future.complete(
                  logResponse(
                      TimeoutNowResponse.builder().withStatus(RaftResponse.Status.OK).build()));
              raft.transition(RaftServer.Role.CANDIDATE);
            });

    return future;
  }

  @Override
  protected VoteResponse handleVote(final VoteRequest request) {
    // Reset the heartbeat timeout if we voted for another candidate.
    final VoteResponse response = super.handleVote(request);
    if (response.voted()) {
      onHeartbeatFromLeader();
    }
    return response;
  }

  /**
   * Stricter than {@link #isRequestFromCurrentLeader}: a TimeoutNow campaigns immediately, so it
   * must prove the sender is the established leader of the <em>current</em> term. A higher term is
   * rejected here (rather than accepted, as append/install/configure do) so it cannot bypass the
   * normal leader-establishment path.
   */
  private boolean isTimeoutNowFromCurrentLeader(final long term, final MemberId leader) {
    final long currentTerm = raft.getTerm();
    final RaftMember currentLeader = raft.getLeader();
    if (term != currentTerm || currentLeader == null || !leader.equals(currentLeader.memberId())) {
      log.debug(
          "Ignoring TimeoutNow from {} in term {}: expected the current leader {} in term {}",
          leader,
          term,
          currentLeader,
          currentTerm);
      return false;
    }
    return true;
  }

  private boolean isRequestFromCurrentLeader(final long term, final MemberId leader) {
    final long currentTerm = raft.getTerm();
    final RaftMember currentLeader = raft.getLeader();
    if (term < currentTerm
        || (term == currentTerm
            && (currentLeader == null || !leader.equals(currentLeader.memberId())))) {
      log.debug(
          "Expected heartbeat from {} in term {}, but received one from {} in term {}, ignoring it",
          currentLeader,
          currentTerm,
          leader,
          leader);
      return false;
    }
    return true;
  }

  private void onHeartbeatFromLeader() {
    raft.checkThread();
    if (!isRunning()) {
      return;
    }

    updateHeartbeat(System.currentTimeMillis());
    electionTimer.reset();
  }

  private void updateHeartbeat(final long currentTimestamp) {
    if (raft.getLastHeartbeat() > 0) {
      raft.getRaftRoleMetrics()
          .observeHeartbeatInterval(currentTimestamp - raft.getLastHeartbeat());
    }

    raft.setLastHeartbeat(currentTimestamp);
  }

  private void schedulePollRequests() {
    raft.checkThread();

    if (!isRunning()) {
      return;
    }

    final var timeSinceLastHeartbeatMs = System.currentTimeMillis() - raft.getLastHeartbeat();
    final var leader =
        Optional.ofNullable(raft.getLeader())
            .map(DefaultRaftMember::memberId)
            .map(MemberId::id)
            .orElse("a known leader");

    log.atLevel(raft.isCampaigningDisallowed() ? Level.DEBUG : Level.INFO)
        .log("No heartbeat from {} since {}ms", leader, timeSinceLastHeartbeatMs);
    raft.getRaftRoleMetrics().countHeartbeatMiss();

    raft.setLeader(null);
    sendPollRequests();
  }

  private void handlePollResponse(
      final AtomicBoolean complete,
      final VoteQuorum quorum,
      final RaftMember member,
      final PollResponse response,
      final Throwable error) {
    raft.checkThread();

    if (isRunning() && !complete.get()) {
      if (error != null) {
        final var cause = FuturesUtil.unwrapCompletionException(error);
        final var status = VoteErrorStatus.of(cause);
        log.atLevel(status.logLevel())
            .log("Poll request to {} failed with {}: {}", member.memberId(), status, cause);
        quorum.fail(member.memberId(), status);
      } else {
        if (response.term() > raft.getTerm()) {
          raft.setTerm(response.term());
        }

        if (!response.accepted()) {
          log.debug("Received rejected poll from {}", member);
          quorum.fail(member.memberId(), VoteErrorStatus.REJECTED);
        } else if (response.term() != raft.getTerm()) {
          log.debug("Received accepted poll for a different term from {}", member);
          quorum.fail(member.memberId(), VoteErrorStatus.INVALID_TERM);
        } else {
          log.debug("Received accepted poll from {}", member);
          quorum.succeed(member.memberId(), response.incarnation());
        }
      }
    }
  }
}
