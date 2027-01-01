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
package io.atomix.raft.impl;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static io.atomix.utils.concurrent.Threads.namedThreads;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.raft.ElectionTimer;
import io.atomix.raft.LeadershipTransferCoordinatorCheck;
import io.atomix.raft.LeadershipTransferWriteBarrier;
import io.atomix.raft.RaftApplicationEntryCommittedPositionListener;
import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.RaftError;
import io.atomix.raft.RaftException.CommitFailedException;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.RaftThreadContextFactory;
import io.atomix.raft.RebalanceConfiguration;
import io.atomix.raft.SnapshotReplicationListener;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.cluster.impl.RaftClusterContext;
import io.atomix.raft.metrics.RaftReplicationMetrics;
import io.atomix.raft.metrics.RaftRoleMetrics;
import io.atomix.raft.metrics.RaftServiceMetrics;
import io.atomix.raft.metrics.RebalanceMetrics;
import io.atomix.raft.partition.RaftElectionConfig;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.AbstractRaftRequest;
import io.atomix.raft.protocol.AbstractRaftResponse;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
import io.atomix.raft.protocol.InstallResponse;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.JoinResponse;
import io.atomix.raft.protocol.LeadershipTransferInitiateResponse;
import io.atomix.raft.protocol.LeaveResponse;
import io.atomix.raft.protocol.PollResponse;
import io.atomix.raft.protocol.ProtocolVersionHandler;
import io.atomix.raft.protocol.RaftRequest;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.RaftResponse.Builder;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.protocol.ReadConfigurationRequest;
import io.atomix.raft.protocol.ReadConfigurationResponse;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TimeoutNowResponse;
import io.atomix.raft.protocol.TransferResponse;
import io.atomix.raft.protocol.VoteResponse;
import io.atomix.raft.roles.ActiveRole;
import io.atomix.raft.roles.CandidateRole;
import io.atomix.raft.roles.FollowerRole;
import io.atomix.raft.roles.InactiveRole;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.roles.PassiveRole;
import io.atomix.raft.roles.PromotableRole;
import io.atomix.raft.roles.RaftRole;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.StorageException;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.storage.system.MetaStore;
import io.atomix.raft.utils.StateUtil;
import io.atomix.raft.zeebe.EntryValidator;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.SegmentInfo;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.camunda.zeebe.util.CheckedRunnable;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.exception.UnrecoverableException;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Manages the volatile state and state transitions of a Raft server.
 *
 * <p>This class is the primary vehicle for managing the state of a server. All state that is shared
 * across roles (i.e. follower, candidate, leader) is stored in the cluster state. This includes
 * Raft-specific state like the current leader and term, the log, and the cluster configuration.
 */
public class RaftContext implements AutoCloseable, HealthMonitorable {

  private static final Logger LOGGER = LoggerFactory.getLogger(RaftContext.class);

  /**
   * Configuration index returned when no configuration is available, i.e. configuration is null .
   */
  private static final long NO_CONFIGURATION_INDEX = -1L;

  private static final String RAFT_ROLE_KEY = "raft-role";

  protected final String name;
  protected final ThreadContext threadContext;
  protected final ClusterMembershipService membershipService;
  protected final RaftClusterContext cluster;
  protected final RaftServerProtocol protocol;
  protected final RaftStorage storage;
  private final RaftElectionConfig electionConfig;
  private final Set<RaftRoleChangeListener> roleChangeListeners = new CopyOnWriteArraySet<>();
  private final Set<Consumer<State>> stateChangeListeners = new CopyOnWriteArraySet<>();
  private final Set<Consumer<RaftMember>> electionListeners = new CopyOnWriteArraySet<>();
  private final Set<RaftCommitListener> commitListeners = new CopyOnWriteArraySet<>();
  private final Set<RaftApplicationEntryCommittedPositionListener> committedEntryListeners =
      new CopyOnWriteArraySet<>();
  private final Set<SnapshotReplicationListener> snapshotReplicationListeners =
      new CopyOnWriteArraySet<>();
  private final Set<Runnable> fencedListeners = new CopyOnWriteArraySet<>();
  private volatile boolean fenced;
  private final Set<FailureListener> failureListeners = new CopyOnWriteArraySet<>();
  private final RaftRoleMetrics raftRoleMetrics;
  private final RebalanceMetrics rebalanceMetrics;
  private final RaftReplicationMetrics replicationMetrics;
  private final MetaStore meta;
  private final RaftLog raftLog;
  private final ReceivableSnapshotStore persistedSnapshotStore;
  private final LogCompactor logCompactor;
  private volatile State state = State.ACTIVE;
  // Some fields are read by external threads. To ensure thread-safe access, we can use the lock for
  // synchronizing write and reads on such fields.
  private final Object externalAccessLock = new Object();
  private RaftRole role = new InactiveRole(this);
  private volatile MemberId leader;
  private volatile long term;
  private MemberId lastVotedFor;
  private long lastVotedForIncarnation;
  private long commitIndex;
  private long firstCommitIndex;
  private volatile boolean started;
  private EntryValidator entryValidator;
  private LeadershipTransferWriteBarrier leadershipTransferWriteBarrier =
      LeadershipTransferWriteBarrier.NONE;
  private LeadershipTransferCoordinatorCheck leadershipTransferCoordinatorCheck =
      LeadershipTransferCoordinatorCheck.NONE;
  // Used for randomizing election timeout
  private final Random random;
  private PersistedSnapshot currentSnapshot;
  private final int snapshotChunkSize;

  private boolean ongoingTransition = false;
  // Raft thread only. Never reset: it lives as long as this context.
  private boolean campaigningDisallowed = false;
  // Keeps track of snapshot replication to notify new listeners about missed events
  private MissedSnapshotReplicationEvents missedSnapshotReplicationEvents =
      MissedSnapshotReplicationEvents.NONE;

  @SuppressWarnings("java:S3077") // allow volatile here, health is immutable
  private volatile HealthReport health;

  private long lastHeartbeat;
  private final RaftPartitionConfig partitionConfig;
  private final PartitionId partitionId;
  private final MeterRegistry meterRegistry;

  // after firstCommitIndex is set it will be null
  private AwaitingReadyCommitListener awaitingReadyCommitListener;

  public RaftContext(
      final String name,
      final PartitionId partitionId,
      final MemberId localMemberId,
      final ClusterMembershipService membershipService,
      final RaftServerProtocol protocol,
      final RaftStorage storage,
      final RaftThreadContextFactory threadContextFactory,
      final Supplier<Random> randomFactory,
      final RaftElectionConfig electionConfig,
      final RaftPartitionConfig partitionConfig,
      final MeterRegistry meterRegistry) {
    this.name = checkNotNull(name, "name cannot be null");
    this.membershipService = checkNotNull(membershipService, "membershipService cannot be null");
    this.protocol = checkNotNull(protocol, "protocol cannot be null");
    this.storage = checkNotNull(storage, "storage cannot be null");
    random = randomFactory.get();
    this.partitionId = partitionId;
    this.meterRegistry = checkNotNull(meterRegistry, "meterRegistry cannot be null");
    health = HealthReport.healthy(this);

    raftRoleMetrics = new RaftRoleMetrics(name, meterRegistry);
    rebalanceMetrics = new RebalanceMetrics(name, meterRegistry);

    this.electionConfig = electionConfig;
    if (electionConfig.isPriorityElectionEnabled()) {
      LOGGER.debug(
          "Priority election is enabled with target priority {} and node priority {}",
          electionConfig.getInitialTargetPriority(),
          electionConfig.getNodePriority());
    }

    // Lock the storage directory.
    if (!storage.lock(localMemberId.id())) {
      throw new StorageException(
          "Failed to acquire storage lock; ensure each Raft server is configured with a distinct storage directory");
    }

    threadContext =
        createThreadContext("raft-server", partitionId, threadContextFactory, localMemberId.id());

    // Open the metadata store.
    meta = storage.openMetaStore();

    // Load the current term and last vote from disk.
    term = meta.loadTerm();
    lastVotedFor = meta.loadVote();
    lastVotedForIncarnation = meta.loadVoteIncarnation();
    // Construct the core log, reader, writer, and compactor.
    raftLog =
        storage.openLog(
            meta,
            () ->
                createThreadContext(
                    "raft-log", partitionId, threadContextFactory, localMemberId.id()));

    // Open the snapshot store.
    persistedSnapshotStore = storage.getPersistedSnapshotStore();
    persistedSnapshotStore.addSnapshotListener(new SnapshotStoreListener());
    // Update the current snapshot because the listener only notifies when a new snapshot is
    // created.
    persistedSnapshotStore
        .getLatestSnapshot()
        .ifPresent(persistedSnapshot -> currentSnapshot = persistedSnapshot);
    StateUtil.verifySnapshotLogConsistent(
        partitionId.number(),
        getCurrentSnapshotIndex(),
        raftLog.getFirstIndex(),
        raftLog.isEmpty(),
        raftLog::reset,
        LOGGER);

    logCompactor =
        new LogCompactor(
            threadContext,
            raftLog,
            partitionConfig.getPreferSnapshotReplicationThreshold(),
            new RaftServiceMetrics(name, meterRegistry));

    snapshotChunkSize = partitionConfig.getSnapshotChunkSize();

    this.partitionConfig = partitionConfig;
    cluster = new RaftClusterContext(localMemberId, this);

    replicationMetrics = new RaftReplicationMetrics(name, meterRegistry);
    replicationMetrics.setAppendIndex(raftLog.getLastIndex());
    lastHeartbeat = System.currentTimeMillis();

    // Register protocol listeners.
    registerHandlers(protocol);
    started = true;

    if (meta.hasCommitIndex()) {
      setCommitIndex(meta.commitIndex());
    }

    LOGGER.debug(
        "Server started with term={}, lastVotedFor={}, lastFlushedIndex={}, commitIndex={}",
        term,
        lastVotedFor,
        meta.loadLastFlushedIndex(),
        commitIndex);

    // initialize the listener after setCommitIndex has been called
    awaitingReadyCommitListener = new AwaitingReadyCommitListener();

    if (!raftLog.isEmpty() && term == 0) {
      // This will only happen when metastore is empty because the node has just restored from a
      // backup. Backup only contains the logs. Other case, where this can happen is when the meta
      // file was manually deleted to recover from an unexpected bug.
      // In both cases, we should not restart the term from 0 because the assumption in raft is that
      // the term always increase. After restore, it is safe to restart the term at the last log's
      // term. During the first election, the term will be incremented by 1.
      // In the second case, it is possible that the actual term is higher. But it is still safe to
      // set it to last log's term because the actual term will be set when this node gets the first
      // message from other healthy replicas.
      setTerm(raftLog.getLastEntry().term());
    }
  }

  private ThreadContext createThreadContext(
      final String name,
      final PartitionId partitionId,
      final RaftThreadContextFactory threadContextFactory,
      final String localMemberId) {
    final var context =
        threadContextFactory.createContext(
            namedThreads("%s-%s-%d".formatted(name, localMemberId, partitionId.number()), LOGGER),
            this::onUncaughtException);
    // in order to set the partition id once in the raft thread
    context.execute(
        () -> {
          MDC.put("partitionId", String.valueOf(partitionId.number()));
          // matches Actor.ACTOR_PROP_PHYSICAL_TENANT
          MDC.put("physicalTenant", partitionId.group());
          MDC.put("actor-name", name + "-" + partitionId.number());
          MDC.put("actor-scheduler", "Broker-" + localMemberId);
          MDC.put(RAFT_ROLE_KEY, Role.INACTIVE.name());
        });
    return context;
  }

  private void onUncaughtException(final Throwable error) {
    LOGGER.error("An uncaught exception occurred, transition to inactive role", error);
    try {
      // to prevent further operations submitted to the threadcontext to execute
      transition(Role.INACTIVE);
    } catch (final Exception e) {
      LOGGER.error("An error occurred when transitioning to inactive, closing the raft context", e);
      close();
    }

    notifyFailureListeners(error);
  }

  private void notifyFailureListeners(final Throwable error) {
    try {
      if (error instanceof UnrecoverableException) {
        health = HealthReport.dead(this).withIssue(error, Instant.now());
        failureListeners.forEach((l) -> l.onUnrecoverableFailure(health));
      } else {
        health = HealthReport.unhealthy(this).withIssue(error, Instant.now());
        failureListeners.forEach((l) -> l.onFailure(health));
      }
    } catch (final Exception e) {
      LOGGER.error("Could not notify failure listeners", e);
    }
  }

  /** Registers server handlers on the configured protocol. */
  private void registerHandlers(final RaftServerProtocol protocol) {
    protocol.registerConfigureHandler(
        request ->
            handleRequestOnContext(
                request,
                () -> request.committed() ? handleFencedNotice(request) : role.onConfigure(request),
                ConfigureResponse::builder));
    protocol.registerInstallHandler(
        request ->
            handleRequestOnContext(
                request, () -> role.onInstall(request), InstallResponse::builder));
    protocol.registerReconfigureHandler(
        request ->
            handleRequestOnContext(
                request, () -> role.onReconfigure(request), ReconfigureResponse::builder));
    protocol.registerForceConfigureHandler(
        request ->
            handleRequestOnContext(
                request, () -> role.onForceConfigure(request), ForceConfigureResponse::builder));
    protocol.registerJoinHandler(
        request ->
            handleRequestOnContext(request, () -> role.onJoin(request), JoinResponse::builder));
    protocol.registerLeaveHandler(
        request ->
            handleRequestOnContext(request, () -> role.onLeave(request), LeaveResponse::builder));
    protocol.registerReadConfigurationHandler(
        request ->
            handleRequestOnContext(
                request,
                () ->
                    isSystemPartition()
                        ? role.onReadConfiguration(request)
                        : CompletableFuture.completedFuture(
                            ReadConfigurationResponse.builder()
                                .withStatus(RaftResponse.Status.ERROR)
                                .withError(
                                    RaftError.Type.UNAVAILABLE,
                                    "Expected a system partition, but this is a data partition")
                                .build()),
                ReadConfigurationResponse::builder));
    protocol.registerTransferHandler(
        request ->
            handleRequestOnContext(
                request, () -> role.onTransfer(request), TransferResponse::builder));
    protocol.registerTimeoutNowHandler(
        request ->
            handleRequestOnContext(
                request, () -> role.onTimeoutNow(request), TimeoutNowResponse::builder));
    protocol.registerLeadershipTransferInitiateHandler(
        request ->
            handleRequestOnContext(
                request,
                () -> role.onLeadershipTransferInitiate(request),
                LeadershipTransferInitiateResponse::builder));
    protocol.registerAppendV1Handler(
        request ->
            handleRequestOnContext(
                request,
                () -> role.onAppend(ProtocolVersionHandler.transform(request)),
                AppendResponse::builder));
    protocol.registerAppendV2Handler(
        request ->
            handleRequestOnContext(
                request,
                () -> role.onAppend(ProtocolVersionHandler.transform(request)),
                AppendResponse::builder));
    protocol.registerPollHandler(
        request ->
            handleRequestOnContext(request, () -> role.onPoll(request), PollResponse::builder));
    protocol.registerVoteHandler(
        request ->
            handleRequestOnContext(request, () -> role.onVote(request), VoteResponse::builder));
  }

  private Either<RaftError, Void> acceptRequest(final RaftRequest request) {
    // Until the start, the server has neither its incarnation nor the configuration it starts
    // with: a configuration that it applied could be older than the stored one, and an answer
    // could count for another life of the member.
    if (!cluster.isStarted()) {
      return Either.left(new RaftError(RaftError.Type.UNAVAILABLE, "The server is not started"));
    }
    final var rejection = rejectionOfFencedSender(request);
    if (rejection != null) {
      return Either.left(rejection);
    }
    final var nonVoter = rejectionOfNonVoterOfForcedConfiguration(request);
    if (nonVoter != null) {
      return Either.left(nonVoter);
    }
    if (isSystemPartition() && request instanceof final ForceConfigureRequest force) {
      final var invalid =
          ReconfigurationHelper.validateForcedTarget(
              this, force.newMembers(), force.fenced(), force.membershipVersion());
      if (invalid != null) {
        return Either.left(new RaftError(RaftError.Type.CONFIGURATION_ERROR, invalid));
      }
    }
    return role.shouldAcceptRequest(request);
  }

  /**
   * A member of the system partition rejects a poll, a vote, an append, an install, a configure and
   * a join request of a sender that is on its fence list, before a role handles it, so that it does
   * not update its term for it. The sender is only the member with this id and this incarnation:
   * another incarnation of the same member is not rejected. The error is {@code FENCED} if the
   * entry is committed in the view of this member, else {@code ILLEGAL_MEMBER_STATE}, which the
   * sender ignores.
   */
  private RaftError rejectionOfFencedSender(final RaftRequest request) {
    if (!isFencingEnabled()
        || !(request instanceof final AbstractRaftRequest sent)
        || !RaftRequest.isRejectedFromFencedSender(request)) {
      return null;
    }
    final var sender = request.from();
    final var incarnation = sent.incarnation();
    if (sender == null || !cluster.isFenced(sender, incarnation)) {
      return null;
    }
    final var type =
        cluster.isCommittedFence(sender, incarnation)
            ? RaftError.Type.FENCED
            : RaftError.Type.ILLEGAL_MEMBER_STATE;
    return new RaftError(
        type,
        "Expected a request of a member that is not fenced, but %s with incarnation %d is on the fence list"
            .formatted(sender, incarnation));
  }

  /**
   * While its configuration is forced, a member of the system partition rejects a poll, a vote, an
   * append, an install and a configure request of a sender that is not a voter of it with this
   * incarnation, before a role handles it. A voter that the force demoted and that missed the
   * request keeps the old configuration; its requests must neither change the term nor reset the
   * election timer while the voters of the forced configuration elect a leader.
   */
  private RaftError rejectionOfNonVoterOfForcedConfiguration(final RaftRequest request) {
    if (!isSystemPartition()
        || !(request instanceof final AbstractRaftRequest sent)
        || !RaftRequest.isRejectedFromFencedSender(request)
        || request instanceof ForceConfigureRequest
        || request instanceof JoinRequest
        || request instanceof ReadConfigurationRequest) {
      return null;
    }
    final var sender = request.from();
    final var current = cluster.getConfiguration();
    if (sender == null || current == null || !current.force()) {
      return null;
    }
    final var incarnation = sent.incarnation();
    final var voter =
        current.newMembers().stream()
            .anyMatch(
                member ->
                    member.memberId().equals(sender)
                        && member.incarnation() == incarnation
                        && member.getType() == Type.ACTIVE);
    return voter
        ? null
        : new RaftError(
            RaftError.Type.ILLEGAL_MEMBER_STATE,
            "Sender is not a voter of the forced configuration");
  }

  /**
   * The fenced notice is the committed configuration of the leader, sent to a member that it
   * fences. It is never applied as a configuration. A member that is on its fence list with its own
   * current incarnation becomes inactive and calls the fenced listeners; any other member ignores
   * it.
   */
  private CompletableFuture<ConfigureResponse> handleFencedNotice(final ConfigureRequest request) {
    if (isFencingEnabled()
        && request
            .fenced()
            .contains(
                new FencedMember(cluster.getLocalMember().memberId(), getLocalIncarnation()))) {
      onFenced(
          "the leader %s sent the committed configuration that fences it"
              .formatted(request.leader()));
    }
    return CompletableFuture.completedFuture(
        ConfigureResponse.builder().withStatus(Status.OK).build());
  }

  /**
   * Makes this server inactive for good and calls the fenced listeners, once. It is called for the
   * system partition only, when this server's own incarnation is on the fence list of a committed
   * configuration, or a member answered a request of this server with {@code FENCED}. Must be
   * called on the Raft thread.
   */
  public void onFenced(final String reason) {
    checkThread();
    if (fenced) {
      return;
    }
    fenced = true;
    LOGGER.warn("This member is fenced, becoming inactive: {}", reason);
    try {
      transition(Role.INACTIVE);
    } catch (final Exception e) {
      LOGGER.error("Failed to become inactive after it was fenced", e);
    }
    for (final var listener : fencedListeners) {
      try {
        listener.run();
      } catch (final Exception e) {
        LOGGER.error("A fenced listener failed", e);
      }
    }
  }

  /** Adds a listener that is called, on the Raft thread, when this member is fenced. */
  public void addFencedListener(final Runnable listener) {
    fencedListeners.add(listener);
  }

  public boolean isFenced() {
    return fenced;
  }

  private <T extends Builder<T, R>, R extends RaftResponse>
      CompletableFuture<R> handleRequestOnContext(
          final RaftRequest request,
          final Supplier<CompletableFuture<R>> function,
          final Supplier<RaftResponse.Builder<T, R>> responseBuilder) {

    final CompletableFuture<R> future = new CompletableFuture<>();
    threadContext.execute(
        () ->
            acceptRequest(request)
                .ifRightOrLeft(
                    ignore ->
                        function
                            .get()
                            .whenComplete(
                                (response, error) -> {
                                  if (error == null) {
                                    future.complete(stamped(response));
                                  } else {
                                    future.completeExceptionally(error);
                                  }
                                }),
                    error -> {
                      final R response =
                          responseBuilder.get().withStatus(Status.ERROR).withError(error).build();
                      LOGGER.trace("Sending {}", response);
                      future.complete(stamped(response));
                    }));

    return future;
  }

  private <R extends RaftResponse> R stamped(final R response) {
    if (response instanceof final AbstractRaftResponse abstractResponse) {
      abstractResponse.stampIncarnation(getLocalIncarnation());
    }
    return response;
  }

  /**
   * Returns the incarnation that requests and responses of this server carry. It can be read from
   * any thread.
   */
  public long getLocalIncarnation() {
    return cluster.getLocalIncarnation();
  }

  /**
   * Decides what to do with the answer of a member to a request of this server: a response of
   * another incarnation than the one that the configuration has for the member is the answer of a
   * member that cannot take part, so it counts as a failed request. This is true for everything
   * that a response can change: the quorum, the votes, the match index and the term. Must be called
   * on the Raft thread, as the configuration changes there.
   *
   * @return the error to handle in place of the response, or the error of the request if it has
   *     one, or null if the response is the answer of the member of the configuration
   */
  public Throwable responseError(
      final MemberId from, final AbstractRaftResponse response, final Throwable error) {
    if (error != null || response == null) {
      return error;
    }
    if (isFencingEnabled() && cluster.isFenced(from, response.incarnation())) {
      return new FencedException(from, response.incarnation());
    }
    final var expected = cluster.getExpectedIncarnation(from);
    if (expected.isPresent() && expected.getAsLong() != response.incarnation()) {
      return new UnexpectedIncarnationException(from, expected.getAsLong(), response.incarnation());
    }
    if (isFencingEnabled()
        && response.status() == Status.ERROR
        && response.error() != null
        && response.error().type() == RaftError.Type.FENCED) {
      onFenced("%s rejected its request as fenced: %s".formatted(from, response.error().message()));
      return new FencedException(
          "%s rejected the request of %s with incarnation %d as fenced"
              .formatted(from, cluster.getLocalMember().memberId(), getLocalIncarnation()));
    }
    return null;
  }

  /**
   * Like {@link #responseError(MemberId, AbstractRaftResponse, Throwable)}, for a vote or a poll:
   * the response also counts as a failed request if the configuration changed since the request was
   * sent. The quorum counts the voters of the configuration the request was sent with, and the
   * member may since have been removed, demoted, or replaced by another incarnation, or other
   * voters may have been added: its answer cannot change the votes. Its term still counts if {@link
   * #isTermOfUnchangedVoter}. Must be called on the Raft thread.
   *
   * @param sentWith the configuration that this server had when the request was sent
   */
  public Throwable responseError(
      final MemberId from,
      final Configuration sentWith,
      final AbstractRaftResponse response,
      final Throwable error) {
    if (error != null || response == null) {
      return error;
    }
    if (cluster.getConfiguration() != sentWith) {
      return new StaleRequestException(from, sentWith);
    }
    return responseError(from, response, null);
  }

  /**
   * Whether the term of a vote or poll response still counts although {@link
   * #responseError(MemberId, Configuration, AbstractRaftResponse, Throwable)} gave the error: the
   * configuration changed, but the member is the same voter, of the same incarnation, in both
   * configurations, and it answered as that incarnation. Without this, a server would keep
   * following a leader of a lower term than the one a voter told it about. Must be called on the
   * Raft thread.
   */
  public boolean isTermOfUnchangedVoter(
      final Throwable error,
      final MemberId from,
      final Configuration sentWith,
      final AbstractRaftResponse response) {
    if (!(error instanceof StaleRequestException) || response == null) {
      return false;
    }
    final var before = voter(sentWith, from);
    final var now = voter(cluster.getConfiguration(), from);
    return before != null
        && now != null
        && before.incarnation() == now.incarnation()
        && now.incarnation() == response.incarnation();
  }

  private static RaftMember voter(final Configuration configuration, final MemberId id) {
    return configuration
        .getMember(id)
        .filter(m -> m.getType() == RaftMember.Type.ACTIVE)
        .orElse(null);
  }

  /** True for the system partition, whose first leader appends a configuration entry. */
  public boolean isSystemPartition() {
    return partitionConfig.isSystemPartition();
  }

  /**
   * Returns true if this partition uses the fence list: members reject requests of fenced senders,
   * the leader sends the fenced notice, and a fenced member becomes inactive. Only the system
   * partition does; data partitions keep incarnation 0 and an empty fence list.
   */
  public boolean isFencingEnabled() {
    return isSystemPartition();
  }

  public int getMaxAppendBatchSize() {
    return partitionConfig.getMaxAppendBatchSize();
  }

  public int getMaxAppendsPerFollower() {
    return partitionConfig.getMaxAppendsPerFollower();
  }

  /**
   * Adds a role change listener. If there isn't currently a transition ongoing the listener is
   * called immediately after adding the listener.
   *
   * @param listener The role change listener.
   */
  public void addRoleChangeListener(final RaftRoleChangeListener listener) {
    threadContext.execute(
        () -> {
          roleChangeListeners.add(listener);

          // When a transition is currently ongoing, then the given
          // listener will be called when the transition completes.
          if (!ongoingTransition) {
            // Otherwise, the listener will called directly for the last
            // completed transition.
            listener.onNewRole(getRole(), getTerm());
          }
        });
  }

  /**
   * Removes a role change listener.
   *
   * @param listener The role change listener.
   */
  public void removeRoleChangeListener(final RaftRoleChangeListener listener) {
    roleChangeListeners.remove(listener);
  }

  /**
   * Adds a state change listener.
   *
   * @param listener The state change listener.
   */
  public void addStateChangeListener(final Consumer<State> listener) {
    listener.accept(state);
    stateChangeListeners.add(listener);
  }

  /**
   * Removes a state change listener.
   *
   * @param listener The state change listener.
   */
  public void removeStateChangeListener(final Consumer<State> listener) {
    stateChangeListeners.remove(listener);
  }

  /**
   * Adds a new commit listener, which will be notified whenever the commit position changes. Note
   * that it will be called on the Raft thread, and as such should not perform any heavy
   * computation.
   *
   * @param commitListener the listener to add
   */
  public void addCommitListener(final RaftCommitListener commitListener) {
    commitListeners.add(commitListener);
  }

  /**
   * Removes registered commit listener
   *
   * @param commitListener the listener to remove
   */
  public void removeCommitListener(final RaftCommitListener commitListener) {
    commitListeners.remove(commitListener);
  }

  /**
   * Adds a new committed entry listener, which will be notified when the Leader commits a new
   * entry. If RAFT runs currently in a Follower role this listeners are not called.
   *
   * <p>Note that it will be called on the Raft thread, and as such should not perform any heavy
   * computation.
   *
   * @param raftApplicationEntryCommittedPositionListener the listener to add
   */
  public void addCommittedEntryListener(
      final RaftApplicationEntryCommittedPositionListener
          raftApplicationEntryCommittedPositionListener) {
    committedEntryListeners.add(raftApplicationEntryCommittedPositionListener);
  }

  /**
   * Removes registered committedEntryListener
   *
   * @param raftApplicationEntryCommittedPositionListener the listener to remove
   */
  public void removeCommittedEntryListener(
      final RaftApplicationEntryCommittedPositionListener
          raftApplicationEntryCommittedPositionListener) {
    committedEntryListeners.remove(raftApplicationEntryCommittedPositionListener);
  }

  /**
   * Notifies all listeners of the latest entry.
   *
   * @param lastCommitIndex index of the most recently committed entry
   */
  public void notifyCommitListeners(final long lastCommitIndex) {
    commitListeners.forEach(listener -> listener.onCommit(lastCommitIndex));
  }

  /**
   * Notifies all listeners of the latest entry.
   *
   * @param committedEntry the most recently committed entry
   */
  public void notifyApplicationEntryCommittedPositionListeners(final long committedEntry) {
    committedEntryListeners.forEach(listener -> listener.onCommit(committedEntry));
  }

  /**
   * Sets the commit index.
   *
   * @param commitIndex The commit index.
   * @return the previous commit index
   */
  public long setCommitIndex(long commitIndex) {
    checkArgument(commitIndex >= 0, "commitIndex must be positive");

    // Do not set the commitIndex to be greater than the events we persisted.
    // In case of a heartbeat, the leader sends its commitIndex which may be greater than what's
    // persisted in case we failed to persist a previous AppendEntries
    commitIndex = Math.min(commitIndex, raftLog.getLastIndex());

    final long previousCommitIndex = this.commitIndex;
    if (commitIndex > previousCommitIndex) {
      if (isLeader()) {
        // leader counts itself in quorum, so in order to commit the leader must persist
        try {
          raftLog.flush();
        } catch (final FlushException e) {
          if (LOGGER.isWarnEnabled()) {
            LOGGER.warn(
                "Failed to flush commit at index %s, resetting journal to %s and stepping down"
                    .formatted(commitIndex, previousCommitIndex),
                e);
          }
          transition(Role.FOLLOWER);
          throw new CommitFailedException(
              "Failed to commit index %s because of a flush error: %s", commitIndex, e);
        }
      }
      raftLog.setCommitIndex(commitIndex);
      this.commitIndex = commitIndex;
      final var clusterConfig = cluster.getConfiguration();
      if (clusterConfig != null) {
        final long configurationIndex = clusterConfig.index();
        if (configurationIndex > previousCommitIndex && configurationIndex <= commitIndex) {
          cluster.commitCurrentConfiguration();
        }
      }
      // Persist the commit index only after the configuration it covers is persisted. This keeps
      // the invariant that a committed configuration entry at or below the stored commit index is
      // always recoverable from the meta store, so startup only needs to search the uncommitted
      // part of the log for configuration entries. The reverse order would allow a crash to leave
      // a stored commit index covering a configuration that is in neither the meta store nor,
      // after restart, in memory.
      meta.storeCommitIndex(commitIndex);
      replicationMetrics.setCommitIndex(commitIndex);
      notifyCommitListeners(commitIndex);
    }
    if (awaitingReadyCommitListener != null) {
      awaitingReadyCommitListener.onCommit(commitIndex);
    }
    return previousCommitIndex;
  }

  /**
   * Adds a new snapshot replication listener, which will be notified before and after a new
   * snapshot is received from a leader. Note that it will be called on the Raft thread, and hence
   * should not perform any heavy computation.
   *
   * @param snapshotReplicationListener the listener to add
   */
  public void addSnapshotReplicationListener(
      final SnapshotReplicationListener snapshotReplicationListener) {
    threadContext.execute(
        () -> {
          snapshotReplicationListeners.add(snapshotReplicationListener);
          // Notify listener immediately if it registered during an ongoing replication.
          // This is to prevent missing necessary state transitions.
          if (role.role() == Role.FOLLOWER) {
            switch (missedSnapshotReplicationEvents) {
              case STARTED -> snapshotReplicationListener.onSnapshotReplicationStarted();
              case COMPLETED -> {
                snapshotReplicationListener.onSnapshotReplicationStarted();
                snapshotReplicationListener.onSnapshotReplicationCompleted(term);
              }
              default -> {}
            }
          }
        });
  }

  /**
   * Removes registered snapshot replication listener
   *
   * @param snapshotReplicationListener the listener to remove
   */
  public void removeSnapshotReplicationListener(
      final SnapshotReplicationListener snapshotReplicationListener) {
    threadContext.execute(() -> snapshotReplicationListeners.remove(snapshotReplicationListener));
  }

  public void notifySnapshotReplicationStarted() {
    threadContext.execute(
        () -> {
          missedSnapshotReplicationEvents = MissedSnapshotReplicationEvents.STARTED;
          snapshotReplicationListeners.forEach(
              SnapshotReplicationListener::onSnapshotReplicationStarted);
        });
  }

  public void notifySnapshotReplicationCompleted() {
    threadContext.execute(
        () -> {
          snapshotReplicationListeners.forEach(l -> l.onSnapshotReplicationCompleted(term));
          missedSnapshotReplicationEvents = MissedSnapshotReplicationEvents.COMPLETED;
        });
  }

  /**
   * Ensures everything written to the log until this point, is flushed to disk. If default raft
   * flush is enabled, then this will not flush because the logs are flushed when necessary to
   * achieve expected consistency guarantees.
   *
   * @return a future to be completed once the log is flushed to disk
   */
  public CompletableFuture<Void> flushLog() {
    // If flush operations are synchronous on the Raft thread, then the log is guaranteed to be
    // flushed by before committing. Hence, there is no need to flush them again here. This is an
    // optimization to ensure we are not unnecessarily blocking raft thread to do an i/o.
    if (raftLog.flushesDirectly()) {
      return CompletableFuture.completedFuture(null);
    }

    return CompletableFuture.runAsync(CheckedRunnable.toUnchecked(raftLog::flush), threadContext);
  }

  /**
   * Adds a leader election listener.
   *
   * @param listener The leader election listener.
   */
  public void addLeaderElectionListener(final Consumer<RaftMember> listener) {
    electionListeners.add(listener);
  }

  /**
   * Removes a leader election listener.
   *
   * @param listener The leader election listener.
   */
  public void removeLeaderElectionListener(final Consumer<RaftMember> listener) {
    electionListeners.remove(listener);
  }

  /**
   * Returns the cluster state.
   *
   * @return The cluster state.
   */
  public RaftClusterContext getCluster() {
    return cluster;
  }

  /**
   * Returns the state leader.
   *
   * @return The state leader.
   */
  public DefaultRaftMember getLeader() {
    // Store in a local variable to prevent race conditions and/or multiple volatile lookups.
    final MemberId leader = this.leader;
    return leader != null ? cluster.getMember(leader) : null;
  }

  /** Transition handler. */
  public void transition(final Role role) {
    checkThread();
    checkNotNull(role);

    if (this.role.role() == role) {
      return;
    }

    // A fenced member stays inactive: a configuration cannot make it a member again, as it starts
    // again without data, as a new incarnation.
    if (fenced && role != Role.INACTIVE) {
      return;
    }

    // A demotion takes effect on the member type when its configuration entry is appended, while
    // the role changes only when it commits. In between, a poll or a timeout-now would make a
    // member
    // that has lost its vote a candidate, so every path to the candidate role is checked here.
    if (role == Role.CANDIDATE && cluster.getLocalMember().getType() != RaftMember.Type.ACTIVE) {
      LOGGER.warn(
          "Expected to transition to CANDIDATE with an ACTIVE local member, but it is {}; staying {}",
          cluster.getLocalMember().getType(),
          this.role.role());
      return;
    }

    LOGGER.info(
        "Transitioning to {}: term={}, lastFlushedIdx={}, commitIdx={}",
        role,
        term,
        raftLog.getLastIndex(),
        raftLog.getCommitIndex());

    startTransition();

    // Close the old state.
    try {
      this.role.stop().get();
    } catch (final InterruptedException | ExecutionException e) {
      throw new IllegalStateException("failed to close Raft state", e);
    }

    MDC.put(RAFT_ROLE_KEY, role.name());

    // Force state transitions to occur synchronously in order to prevent race conditions.
    try {
      final RaftRole newRole = createRole(role);
      synchronized (externalAccessLock) {
        // role is accessed by external threads. To ensure thread-safe access, we need to
        // synchronize the udpate.
        this.role = newRole;
      }
      this.role.start().get();
    } catch (final CorruptedJournalException e) {
      // A vote response can start the leader before any heartbeat can report the failure.
      onUncaughtException(e);
      return;
    } catch (final InterruptedException | ExecutionException e) {
      throw new IllegalStateException("failed to initialize Raft state", e);
    }

    // A single member starts the leader inside the candidate transition.
    if (!this.role.role().active() && role.active() && !health.isDead()) {
      health = HealthReport.healthy(this);
      failureListeners.forEach(l -> l.onRecovered(health));
    }

    if (this.role.role() == role) {
      if (this.role.role() == Role.LEADER) {
        // It is safe to assume that transition to leader is only complete after the initial entries
        // are committed.
        final var leaderRole = (LeaderRole) this.role;
        leaderRole.onInitialEntriesCommitted(
            () -> {
              if (this.role == leaderRole) { // ensure no other role change happened in between
                notifyRoleChangeListeners();
                // Transitioning to leader completes
                // once the initial entry gets committed
                completeTransition();
              }
            });
      } else {
        notifyRoleChangeListeners();
        completeTransition();
      }
    }
  }

  public MeterRegistry getMeterRegistry() {
    return meterRegistry;
  }

  /**
   * Whether this node may start elections. Must be read on the Raft thread. A node that may not
   * campaign still grants votes and polls.
   */
  public boolean isCampaigningDisallowed() {
    return campaigningDisallowed;
  }

  /**
   * Permanently prevents this node from starting elections until the context is closed. Unlike
   * {@link #transition(Role)} this does not step down a leader, the caller is responsible for that.
   * A candidate falls back to follower.
   *
   * @return a future that completes once the flag is set, on the Raft thread
   */
  public CompletableFuture<Void> disallowCampaigning() {
    return CompletableFuture.runAsync(
        () -> {
          if (!campaigningDisallowed) {
            LOGGER.info("This node will not campaign for leadership anymore");
          }
          campaigningDisallowed = true;
          if (role.role() == Role.CANDIDATE) {
            transition(Role.FOLLOWER);
          }
        },
        threadContext);
  }

  private void startTransition() {
    ongoingTransition = true;
  }

  private void completeTransition() {
    missedSnapshotReplicationEvents = MissedSnapshotReplicationEvents.NONE;
    ongoingTransition = false;
  }

  private void notifyRoleChangeListeners() {
    try {
      roleChangeListeners.forEach(l -> l.onNewRole(role.role(), getTerm()));
    } catch (final Exception exception) {
      LOGGER.error("Unexpected error on calling role change listeners.", exception);
    }
  }

  /** Checks that the current thread is the state context thread. */
  public void checkThread() {
    threadContext.checkThread();
  }

  /** Creates an internal state for the given state type. */
  private RaftRole createRole(final Role role) {
    switch (role) {
      case INACTIVE:
        raftRoleMetrics.becomingInactive();
        return new InactiveRole(this);
      case PASSIVE:
        return new PassiveRole(this);
      case PROMOTABLE:
        return new PromotableRole(this);
      case FOLLOWER:
        raftRoleMetrics.becomingFollower();
        return new FollowerRole(this, this::createElectionTimer);
      case CANDIDATE:
        raftRoleMetrics.becomingCandidate();
        return new CandidateRole(this);
      case LEADER:
        raftRoleMetrics.becomingLeader();
        return new LeaderRole(this);
      default:
        throw new AssertionError();
    }
  }

  private ElectionTimer createElectionTimer(final Runnable triggerElection, final Logger log) {
    if (electionConfig.isPriorityElectionEnabled()) {
      return new PriorityElectionTimer(
          partitionConfig.getElectionTimeout(),
          threadContext,
          triggerElection,
          log,
          electionConfig.getInitialTargetPriority(),
          electionConfig.getNodePriority());
    } else {
      return new RandomizedElectionTimer(
          partitionConfig.getElectionTimeout(), threadContext, random, triggerElection, log);
    }
  }

  /** Transitions the server to the base state for the given member type. */
  public void transition(final Type type) {
    switch (type) {
      case ACTIVE:
        if (!(role instanceof ActiveRole)) {
          transition(Role.FOLLOWER);
        }
        break;
      case PROMOTABLE:
        if (role.role() != Role.PROMOTABLE) {
          transition(Role.PROMOTABLE);
        }
        break;
      case PASSIVE:
        if (role.role() != Role.PASSIVE) {
          transition(Role.PASSIVE);
        }
        break;
      default:
        if (role.role() != Role.INACTIVE) {
          transition(Role.INACTIVE);
        }
        break;
    }
  }

  @Override
  public void close() {
    LOGGER.debug(
        "Closing RaftContext: term={}, commitIdx={}, lastFlushedIdx={}",
        term,
        raftLog.getCommitIndex(),
        raftLog.getLastIndex());
    raftRoleMetrics.becomingInactive();
    started = false;
    // Unregister protocol listeners.
    unregisterHandlers(protocol);

    // Stop the current role before closing the log. A running role may have queued tasks on the
    // thread context that append to the log, for example a leader coming out of joint consensus.
    // Such tasks bail out once the role is no longer running, but if they run against a closed
    // journal, they write into unmapped memory and crash the JVM.
    try {
      role.stop().get();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      LOGGER.error("Interrupted while stopping role {} on close", role.role(), e);
    } catch (final Exception e) {
      LOGGER.error("Failed to stop role {} on close", role.role(), e);
    }

    // Close the log.
    try {
      raftLog.close();
    } catch (final Exception e) {
      LOGGER.error("Failed to close raft log", e);
    }

    // Close the metastore.
    try {
      meta.close();
    } catch (final Exception e) {
      LOGGER.error("Failed to close metastore", e);
    }

    LOGGER.debug("Raft context closed");
    // close thread contexts
    threadContext.close();
  }

  /** Unregisters server handlers on the configured protocol. */
  private void unregisterHandlers(final RaftServerProtocol protocol) {
    protocol.unregisterConfigureHandler();
    protocol.unregisterInstallHandler();
    protocol.unregisterReconfigureHandler();
    protocol.unregisterForceConfigureHandler();
    protocol.unregisterJoinHandler();
    protocol.unregisterLeaveHandler();
    protocol.unregisterReadConfigurationHandler();
    protocol.unregisterTransferHandler();
    protocol.unregisterTimeoutNowHandler();
    protocol.unregisterLeadershipTransferInitiateHandler();
    protocol.unregisterAppendHandler();
    protocol.unregisterPollHandler();
    protocol.unregisterVoteHandler();
  }

  @Override
  public String toString() {
    return getClass().getCanonicalName();
  }

  /**
   * Returns the commit index.
   *
   * @return The commit index.
   */
  public long getCommitIndex() {
    return commitIndex;
  }

  /**
   * Returns the election timeout.
   *
   * @return The election timeout.
   */
  public Duration getElectionTimeout() {
    return partitionConfig.getElectionTimeout();
  }

  /**
   * Returns the configuration change timeout.
   *
   * @return The configuration change timeout.
   */
  public Duration getConfigurationChangeTimeout() {
    return partitionConfig.getConfigurationChangeTimeout();
  }

  /**
   * Returns the join catch-up timeout.
   *
   * @return The join catch-up timeout.
   */
  public Duration getJoinCatchUpTimeout() {
    return partitionConfig.getJoinCatchUpTimeout();
  }

  /**
   * Returns the first commit index.
   *
   * @return The first commit index.
   */
  public long getFirstCommitIndex() {
    return firstCommitIndex;
  }

  /**
   * Sets the first commit index.
   *
   * @param firstCommitIndex The first commit index.
   */
  public void setFirstCommitIndex(final long firstCommitIndex, final long lastFlushedIndex) {
    if (this.firstCommitIndex == 0) {
      if (firstCommitIndex == 0) {
        return;
      }

      // To detect if the current leader has experienced data loss we need to check both its
      // commitIndex and the lastFlushedIndex:
      // the previous leader may have already committed lastFlushedIndex before crashing,
      // but failed to replicate the commit to the new leader.
      // In this situation, the commitIndex of the leader may be smaller than the one in this node,
      // but both nodes agree that events <= lastFlushedIndex have been persisted.
      if (firstCommitIndex < commitIndex && lastFlushedIndex < commitIndex) {
        final var errorMessage =
            String.format(
                """
                   Expected to set first commit position to after restart, but firstCommitIndex(%d), lastflushedIndex(%d) < commitIndex(%d). \
                   While commitIndex is the last committed index, persisted in the metadata file. \
                   This means a majority of nodes has lost committed data: \
                   This node will become inactive to avoid overwriting previously committed data, \
                   but the leader have formed a quorum and will continue to commit new events, \
                   creating an inconsistent timeline of events: \
                   THE CLUSTER SHOULD BE STOPPED IMMEDIATELY to further prevent inconsistencies.""",
                firstCommitIndex, lastFlushedIndex, commitIndex);
        throw new IllegalStateException(errorMessage);
      }
      this.firstCommitIndex = firstCommitIndex;
      LOGGER.info(
          "Setting firstCommitIndex to {}. RaftServer is ready only after it has committed events up to this index",
          firstCommitIndex);
    }
  }

  /**
   * Returns the heartbeat interval.
   *
   * @return The heartbeat interval.
   */
  public Duration getHeartbeatInterval() {
    return partitionConfig.getHeartbeatInterval();
  }

  /**
   * Returns the entry validator to be called when an entry is appended.
   *
   * @return The entry validator.
   */
  public EntryValidator getEntryValidator() {
    return entryValidator;
  }

  /**
   * Sets the entry validator to be called when an entry is appended.
   *
   * @param validator The entry validator.
   */
  public void setEntryValidator(final EntryValidator validator) {
    entryValidator = validator;
  }

  /**
   * The broker-supplied barrier the leader uses to freeze/unfreeze the partition's writes during a
   * coordinated leadership transfer. Defaults to {@link LeadershipTransferWriteBarrier#NONE} when
   * no broker is attached. Must be read on the Raft thread.
   */
  public LeadershipTransferWriteBarrier getLeadershipTransferWriteBarrier() {
    return leadershipTransferWriteBarrier;
  }

  /**
   * Registers the barrier the broker attaches on its own thread. Applied on the Raft thread, so the
   * registration only takes effect once the Raft thread picks it up.
   */
  public void setLeadershipTransferWriteBarrier(final LeadershipTransferWriteBarrier barrier) {
    threadContext.execute(() -> leadershipTransferWriteBarrier = barrier);
  }

  /**
   * The broker-supplied check deciding whether the node requesting a transfer is the cluster's
   * rebalancing coordinator. Defaults to {@link LeadershipTransferCoordinatorCheck#NONE} when no
   * broker is attached. Must be read on the Raft thread.
   */
  public LeadershipTransferCoordinatorCheck getLeadershipTransferCoordinatorCheck() {
    return leadershipTransferCoordinatorCheck;
  }

  /**
   * Registers the check the broker attaches on its own thread. Applied on the Raft thread, so the
   * registration only takes effect once the Raft thread picks it up; the returned future completes
   * once it has, so callers that must not proceed until the check is live can await it.
   */
  public CompletableFuture<Void> setLeadershipTransferCoordinatorCheck(
      final LeadershipTransferCoordinatorCheck check) {
    final var applied = new CompletableFuture<Void>();
    threadContext.execute(
        () -> {
          leadershipTransferCoordinatorCheck = check;
          applied.complete(null);
        });
    return applied;
  }

  /**
   * Returns the state last voted for candidate.
   *
   * @return The state last voted for candidate.
   */
  public MemberId getLastVotedFor() {
    return lastVotedFor;
  }

  /**
   * Returns true if this server voted in its term for the given incarnation of the candidate.
   * Another incarnation of the same member is another candidate, which does not have the vote.
   */
  public boolean hasVotedFor(final MemberId candidate, final long incarnation) {
    return candidate.equals(lastVotedFor) && lastVotedForIncarnation == incarnation;
  }

  /**
   * Sets the state last voted for candidate, and which incarnation of it has the vote.
   *
   * @param candidate The candidate that was voted for.
   * @param incarnation The incarnation of the candidate.
   */
  public void setLastVotedFor(final MemberId candidate, final long incarnation) {
    // If we've already voted for another candidate in this term then the last voted for candidate
    // cannot be overridden.
    checkState(!(lastVotedFor != null && candidate != null), "Already voted for another candidate");
    lastVotedFor = candidate;
    lastVotedForIncarnation = candidate != null ? incarnation : 0;
    meta.storeVote(lastVotedFor, lastVotedForIncarnation);

    if (candidate != null) {
      LOGGER.debug("Voted for {}", candidate);
    } else {
      LOGGER.trace("Reset last voted for");
    }
  }

  /**
   * Returns the server log.
   *
   * @return The server log.
   */
  public RaftLog getLog() {
    return raftLog;
  }

  /**
   * Returns the cluster service.
   *
   * @return the cluster service
   */
  public ClusterMembershipService getMembershipService() {
    return membershipService;
  }

  /**
   * Returns the server metadata store.
   *
   * @return The server metadata store.
   */
  public MetaStore getMetaStore() {
    return meta;
  }

  /**
   * Returns the server name.
   *
   * @return The server name.
   */
  public String getName() {
    return name;
  }

  @Override
  public String componentName() {
    return name;
  }

  @Override
  public HealthReport getHealthReport() {
    return health;
  }

  /** Adds a failure listener which will be invoked when an uncaught exception occurs */
  @Override
  public void addFailureListener(final FailureListener listener) {
    failureListeners.add(listener);
  }

  /** Remove a failure listener */
  @Override
  public void removeFailureListener(final FailureListener listener) {
    failureListeners.remove(listener);
  }

  /**
   * Returns the server protocol.
   *
   * @return The server protocol.
   */
  public RaftServerProtocol getProtocol() {
    return protocol;
  }

  /**
   * Returns the current server state.
   *
   * @return The current server state.
   */
  public RaftRole getRaftRole() {
    // This method is accessed by external threads. To ensure thread-safe access, we need to
    // synchronize access to role.
    synchronized (externalAccessLock) {
      return role;
    }
  }

  public RaftRoleMetrics getRaftRoleMetrics() {
    return raftRoleMetrics;
  }

  public RebalanceMetrics getRebalanceMetrics() {
    return rebalanceMetrics;
  }

  /**
   * Returns the current server role.
   *
   * @return The current server role.
   */
  public Role getRole() {
    return getRaftRole().role();
  }

  /**
   * Returns the server state machine.
   *
   * @return The log compactor.
   */
  public LogCompactor getLogCompactor() {
    return logCompactor;
  }

  /**
   * Returns the server snapshot store.
   *
   * @return The server snapshot store.
   */
  public ReceivableSnapshotStore getPersistedSnapshotStore() {
    return persistedSnapshotStore;
  }

  /**
   * Returns the current server state.
   *
   * @return the current server state
   */
  public State getState() {
    return state;
  }

  /**
   * Returns the server storage.
   *
   * @return The server storage.
   */
  public RaftStorage getStorage() {
    return storage;
  }

  /**
   * Returns the state term.
   *
   * @return The state term.
   */
  public long getTerm() {
    return term;
  }

  /**
   * Sets the state term.
   *
   * @param term The state term.
   */
  public void setTerm(final long term) {
    if (term > this.term) {
      this.term = term;
      leader = null;
      lastVotedFor = null;
      lastVotedForIncarnation = 0;
      meta.storeTerm(this.term);
      meta.clearVote();
      LOGGER.debug("Set term {}", term);
    }
  }

  /**
   * Returns the execution context.
   *
   * @return The execution context.
   */
  public ThreadContext getThreadContext() {
    return threadContext;
  }

  /**
   * Returns a boolean indicating whether this server is the current leader.
   *
   * @return Indicates whether this server is the leader.
   */
  public boolean isLeader() {
    final MemberId leader = this.leader;
    return leader != null && leader.equals(cluster.getLocalMember().memberId());
  }

  /**
   * Sets the state leader.
   *
   * @param leader The state leader.
   */
  public void setLeader(final MemberId leader) {
    if (!Objects.equals(this.leader, leader)) {
      if (leader == null) {
        this.leader = null;
      } else {
        // If a valid leader ID was specified, it must be a member that's currently a member of the
        // ACTIVE members configuration. Note that we don't throw exceptions for unknown members.
        // It's possible that a failure following a configuration change could result in an unknown
        // leader sending AppendRequest to this server. Simply configure the leader if it's known.
        final DefaultRaftMember member = cluster.getMember(leader);
        if (member != null) {
          this.leader = leader;
          LOGGER.info("Found leader {}", member.memberId());
          electionListeners.forEach(l -> l.accept(member));
        }
      }

      LOGGER.trace("Set leader {}", this.leader);
    }
  }

  public PersistedSnapshot getCurrentSnapshot() {
    return currentSnapshot;
  }

  public void updateCurrentSnapshot() {
    checkThread();
    // Get the latest snapshot from snapshot store because it might have been updated already before
    // this listener is executed
    currentSnapshot = persistedSnapshotStore.getLatestSnapshot().orElse(null);
    LOGGER.trace("Set currentSnapshot to {}", currentSnapshot);
    logCompactor.compactFromSnapshots(persistedSnapshotStore);
  }

  public long getCurrentSnapshotIndex() {
    return currentSnapshot != null ? currentSnapshot.getIndex() : 0L;
  }

  /**
   * @return the current configuration index or -1 if there is no configuration yet.
   */
  public long getCurrentConfigurationIndex() {
    final var configuration = cluster.getConfiguration();
    return configuration != null ? configuration.index() : NO_CONFIGURATION_INDEX;
  }

  public boolean isRunning() {
    return started;
  }

  public RaftReplicationMetrics getReplicationMetrics() {
    return replicationMetrics;
  }

  public Random getRandom() {
    return random;
  }

  public long getLastHeartbeat() {
    return lastHeartbeat;
  }

  public void setLastHeartbeat(final long lastHeartbeat) {
    this.lastHeartbeat = lastHeartbeat;
  }

  public void resetLastHeartbeat() {
    setLastHeartbeat(System.currentTimeMillis());
  }

  public int getMinStepDownFailureCount() {
    return partitionConfig.getMinStepDownFailureCount();
  }

  /**
   * The settings bounding a coordinated leadership transfer as configured on this member. A
   * coordinator may override them per transfer, so a transfer in flight uses whatever it resolved
   * on acceptance rather than reading these again.
   */
  public RebalanceConfiguration getRebalanceConfiguration() {
    return new RebalanceConfiguration(
        partitionConfig.getRebalanceReplicationLagThreshold(),
        partitionConfig.getRebalanceReplicationTimeout(),
        partitionConfig.getRebalanceMaxTransferAttempts());
  }

  public Duration getMaxQuorumResponseTimeout() {
    return partitionConfig.getMaxQuorumResponseTimeout();
  }

  public int getPreferSnapshotReplicationThreshold() {
    return partitionConfig.getPreferSnapshotReplicationThreshold();
  }

  public long getPromotionLagThreshold() {
    return partitionConfig.getPromotionLagThreshold();
  }

  public void setPreferSnapshotReplicationThreshold(final int snapshotReplicationThreshold) {
    partitionConfig.setPreferSnapshotReplicationThreshold(snapshotReplicationThreshold);
  }

  public CompletableFuture<Void> reconfigurePriority(final int newPriority) {
    final CompletableFuture<Void> configureFuture = new CompletableFuture<>();
    threadContext.execute(
        () -> {
          electionConfig.setNodePriority(newPriority);
          if (role instanceof final FollowerRole followerRole
              && followerRole.getElectionTimer()
                  instanceof final PriorityElectionTimer priorityElectionTimer) {
            priorityElectionTimer.setNodePriority(newPriority);
          }
          configureFuture.complete(null);
        });
    return configureFuture;
  }

  public int getPartitionId() {
    return partitionId.number();
  }

  public void updateState(final State newState) {
    if (state != newState) {
      state = newState;
      stateChangeListeners.forEach(l -> l.accept(state));
    }
  }

  public int getSnapshotChunkSize() {
    return snapshotChunkSize;
  }

  public CompletableFuture<SegmentInfo> getTailSegments(final long index) {
    final var fut = new CompletableFuture<SegmentInfo>();
    threadContext.execute(
        () -> {
          final var segments = raftLog.getTailSegments(index);
          fut.complete(segments);
        });
    return fut;
  }

  /** The member is on the fence list, or fenced this server, so its answer is not an answer. */
  public static final class FencedException extends RuntimeException {
    FencedException(final MemberId member, final long incarnation) {
      super(
          "Expected a response of a member that is not fenced, but %s with incarnation %d is fenced"
              .formatted(member, incarnation));
    }

    FencedException(final String message) {
      super(message);
    }
  }

  /** The member answered as another life of the member than the one that the configuration has. */
  public static final class UnexpectedIncarnationException extends RuntimeException {
    UnexpectedIncarnationException(final MemberId member, final long expected, final long actual) {
      super(
          "Expected a response of incarnation %d of member %s, as in the configuration, but got incarnation %d"
              .formatted(expected, member, actual));
    }
  }

  /** The configuration changed while the request was in flight. */
  public static final class StaleRequestException extends RuntimeException {
    StaleRequestException(final MemberId member, final Configuration sentWith) {
      super(
          "The request to member %s was sent with configuration %d, which was replaced since"
              .formatted(member, sentWith.index()));
    }
  }

  /** Raft server state. */
  public enum State {
    ACTIVE,
    READY,
    LEFT,
  }

  /**
   * Keeps track of potentially missed snapshot replication events to properly notify newly
   * registered listeners.
   */
  private enum MissedSnapshotReplicationEvents {
    NONE,
    STARTED,
    COMPLETED
  }

  private final class SnapshotStoreListener implements PersistedSnapshotListener {

    @Override
    public void onNewSnapshot(final PersistedSnapshot newPersistedSnapshot) {
      threadContext.execute(RaftContext.this::updateCurrentSnapshot);
    }

    @Override
    public void onCompactionBoundChanged() {
      threadContext.execute(() -> logCompactor.compactFromSnapshots(persistedSnapshotStore));
    }
  }

  /** Commit listener is active only until the server is ready */
  final class AwaitingReadyCommitListener implements RaftCommitListener {
    private final Logger throttledLogger = new ThrottledLogger(LOGGER, Duration.ofSeconds(30));

    @Override
    public void onCommit(final long index) {
      // On start up, set the state to READY after the follower has caught up with the leader
      // https://github.com/zeebe-io/zeebe/issues/4877
      if (index >= firstCommitIndex) {
        LOGGER.info("Commit index is {}. RaftServer is ready", index);
        updateState(State.READY);
        awaitingReadyCommitListener = null;
      } else {
        throttledLogger.info(
            "Commit index is {}. RaftServer is ready only after it has committed events up to index {}",
            commitIndex,
            firstCommitIndex);
      }
    }
  }
}
