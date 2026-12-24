/*
 * Copyright 2016-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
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
package io.atomix.raft.partition.impl;

import static io.atomix.raft.partition.RaftPartition.PARTITION_NAME_FORMAT;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.primitive.partition.Partition;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.LeadershipTransferCoordinatorCheck;
import io.atomix.raft.LeadershipTransferResult;
import io.atomix.raft.LeadershipTransferWriteBarrier;
import io.atomix.raft.RaftApplicationEntryCommittedPositionListener;
import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.RaftThreadContextFactory;
import io.atomix.raft.SnapshotReplicationListener;
import io.atomix.raft.cluster.MemberReplicationState;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.metrics.RaftRequestMetrics;
import io.atomix.raft.metrics.RaftStartupMetrics;
import io.atomix.raft.partition.RaftElectionConfig;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.partition.RaftStorageConfig;
import io.atomix.raft.roles.RaftRole;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.zeebe.ZeebeLogAppender;
import io.atomix.utils.serializer.Serializer;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.journal.SegmentInfo;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@link Partition} server. */
public class RaftPartitionServer implements HealthMonitorable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RaftPartitionServer.class);

  private final MemberId localMemberId;
  private final RaftPartition partition;
  private final RaftPartitionConfig config;
  private final ClusterMembershipService membershipService;
  private final ClusterCommunicationService clusterCommunicator;
  private final PartitionMetadata partitionMetadata;
  private final Duration requestTimeout;
  private final Duration snapshotRequestTimeout;
  private final Duration configurationChangeTimeout;

  private final ReceivableSnapshotStore persistedSnapshotStore;
  private final RaftServer server;
  private final MeterRegistry meterRegistry;
  private final @Nullable RaftThreadContextFactory threadContextFactory;

  public RaftPartitionServer(
      final RaftPartition partition,
      final RaftPartitionConfig config,
      final MemberId localMemberId,
      final ClusterMembershipService membershipService,
      final ClusterCommunicationService clusterCommunicator,
      final ReceivableSnapshotStore persistedSnapshotStore,
      final PartitionMetadata partitionMetadata,
      final MeterRegistry meterRegistry) {
    this(
        partition,
        config,
        localMemberId,
        membershipService,
        clusterCommunicator,
        persistedSnapshotStore,
        partitionMetadata,
        meterRegistry,
        null);
  }

  public RaftPartitionServer(
      final RaftPartition partition,
      final RaftPartitionConfig config,
      final MemberId localMemberId,
      final ClusterMembershipService membershipService,
      final ClusterCommunicationService clusterCommunicator,
      final ReceivableSnapshotStore persistedSnapshotStore,
      final PartitionMetadata partitionMetadata,
      final MeterRegistry meterRegistry,
      final @Nullable RaftThreadContextFactory threadContextFactory) {
    this.threadContextFactory = threadContextFactory;
    this.partition = partition;
    this.config = config;
    this.localMemberId = localMemberId;
    this.membershipService = membershipService;
    this.clusterCommunicator = clusterCommunicator;
    this.meterRegistry = meterRegistry;
    this.persistedSnapshotStore = persistedSnapshotStore;
    this.partitionMetadata = partitionMetadata;
    requestTimeout = config.getRequestTimeout();
    snapshotRequestTimeout = config.getSnapshotRequestTimeout();
    configurationChangeTimeout = config.getConfigurationChangeTimeout();
    server = buildServer(meterRegistry);
  }

  /**
   * Bootstraps the partition with typed members, so that only some members are voters. See {@link
   * RaftServer#bootstrap(Map)}.
   */
  public CompletableFuture<RaftPartitionServer> bootstrap(final Map<MemberId, Type> members) {
    final var raftStartupMetrics = new RaftStartupMetrics(partition.name(), meterRegistry);
    LOGGER.info("Server bootstrapping partition {}", partition.id());
    final long bootstrapStartTime = System.currentTimeMillis();
    return server
        .bootstrap(members)
        .whenComplete(
            (r, e) -> {
              if (e == null) {
                final long endTime = System.currentTimeMillis();
                raftStartupMetrics.observeBootstrapDuration(endTime - bootstrapStartTime);
                LOGGER.info(
                    "Server successfully bootstrapped partition {} in {}ms",
                    partition.id(),
                    endTime - bootstrapStartTime);
              } else {
                LOGGER.warn("Server bootstrap failed for partition {}", partition.id(), e);
              }
            })
        .thenApply(v -> this);
  }

  public CompletableFuture<RaftPartitionServer> join(final Type type) {
    final var metrics = new RaftStartupMetrics(partition.name(), meterRegistry);
    final long joinStartTime = System.currentTimeMillis();
    LOGGER.info("Server joining partition {} as {}", partition.id(), type);
    return server
        .join(type, partitionMetadata.members())
        .whenComplete(
            (r, e) -> {
              if (e == null) {
                final long endTime = System.currentTimeMillis();
                metrics.observeJoinDuration(endTime - joinStartTime);
                LOGGER.info(
                    "Server successfully joined partition {} in {}ms",
                    partition.id(),
                    endTime - joinStartTime);
              } else {
                LOGGER.warn("Server join failed for partition {}", partition.id(), e);
              }
            })
        .thenApply(v -> this);
  }

  /** See {@link RaftServer#startWithoutConfiguration()}. */
  public CompletableFuture<RaftPartitionServer> startWithoutConfiguration() {
    LOGGER.info("Server starting partition {} without a configuration", partition.id());
    return server.startWithoutConfiguration().thenApply(v -> this);
  }

  public CompletableFuture<RaftPartitionServer> leave() {
    return server.leave().thenApply(v -> this);
  }

  /**
   * Promotes the local member to {@link Type#ACTIVE} via a reconfiguration that is forwarded to the
   * current leader, making it a full voting member. This is the second phase of the two-phase join
   * flow for members that joined as {@link Type#PROMOTABLE} and have caught up to the leader's log.
   *
   * <p>{@code NO_LEADER}, {@code UNAVAILABLE} and {@code PROTOCOL_ERROR} responses are retried
   * internally without a deadline. A {@code CONFIGURATION_ERROR} - the member is not caught up yet,
   * another configuration change is in progress, or the request was built from a stale
   * configuration view - fails the returned future and the caller is expected to retry. There is no
   * production caller yet; this supports the dynamic-config orchestration of two-phase joins
   * (#57392).
   *
   * @return a future to be completed once the local member is an ACTIVE part of the committed
   *     configuration
   */
  public CompletableFuture<RaftPartitionServer> promoteMember() {
    return server.cluster().getLocalMember().promote(Type.ACTIVE).thenApply(v -> this);
  }

  /**
   * Demotes the local member to {@link Type#PASSIVE} via a reconfiguration that is forwarded to the
   * current leader, removing it from all quorums. This is the first phase of a two-phase leave:
   * demote, then {@link #leave()}, so that the removal can commit without the departing member's
   * participation. The target is PASSIVE rather than PROMOTABLE because a departing member has no
   * promotion intent and must not be shipped the leader's uncommitted tail.
   *
   * <p>{@code NO_LEADER}, {@code UNAVAILABLE} and {@code PROTOCOL_ERROR} responses are retried
   * internally without a deadline. A {@code CONFIGURATION_ERROR} - e.g. another configuration
   * change is in progress or the request was built from a stale configuration view - fails the
   * returned future and the caller is expected to retry. There is no production caller yet; this
   * supports the dynamic-config orchestration of two-phase leaves (#57392).
   *
   * @return a future to be completed once the local member is a PASSIVE part of the committed
   *     configuration
   */
  public CompletableFuture<RaftPartitionServer> demoteMember() {
    return server.cluster().getLocalMember().demote(Type.PASSIVE).thenApply(v -> this);
  }

  public CompletableFuture<RaftPartitionServer> forceReconfigure(
      final Map<MemberId, Type> members) {
    return server.forceConfigure(members).thenApply(v -> this);
  }

  public CompletableFuture<Void> stop() {
    return server != null ? server.shutdown() : CompletableFuture.completedFuture(null);
  }

  public CompletableFuture<Void> reconfigurePriority(final int newPriority) {
    return server.reconfigurePriority(newPriority);
  }

  private RaftServer buildServer(final MeterRegistry meterRegistry) {
    final var electionConfig =
        config.isPriorityElectionEnabled()
            ? RaftElectionConfig.ofPriorityElection(
                partitionMetadata.getTargetPriority(), partitionMetadata.getPriority(localMemberId))
            : RaftElectionConfig.ofDefaultElection();

    final var builder =
        RaftServer.builder(localMemberId)
            .withName(partition.name())
            .withPartitionId(partition.id())
            .withMembershipService(membershipService)
            .withProtocol(createServerProtocol())
            .withPartitionConfig(config)
            .withStorage(createRaftStorage())
            .withEntryValidator(config.getEntryValidator())
            .withElectionConfig(electionConfig)
            .withMeterRegistry(meterRegistry);
    if (threadContextFactory != null) {
      builder.withThreadContextFactory(threadContextFactory);
    }
    return builder.build();
  }

  public CompletableFuture<Void> flushLog() {
    return server.flushLog();
  }

  /**
   * Opens a reader over the committed entries. It fails with a {@link
   * io.camunda.zeebe.journal.CorruptedJournalException} when a committed entry cannot be read back,
   * so that whoever consumes the log does not mistake lost entries for the end of the log.
   */
  public RaftLogReader openReader() {
    return server.getContext().getLog().openCommittedReaderFailingOnMissingEntries();
  }

  public RaftLogReader openUncommittedReader() {
    return server.getContext().getLog().openUncommittedReader();
  }

  /** Returns the current committed Raft log index for this partition. */
  public long getCommitIndex() {
    return server.getContext().getLog().getCommitIndex();
  }

  public void addRoleChangeListener(final RaftRoleChangeListener listener) {
    server.addRoleChangeListener(listener);
  }

  @Override
  public String componentName() {
    return getClass().getSimpleName();
  }

  @Override
  public HealthReport getHealthReport() {
    return server.getContext().getHealthReport();
  }

  public void addFencedListener(final Runnable listener) {
    server.addFencedListener(listener);
  }

  /** See {@link RaftServer#addConfigurationListener(Consumer)}. */
  public void addConfigurationListener(final Consumer<@Nullable RaftConfigurationView> listener) {
    server.addConfigurationListener(listener);
  }

  /** See {@link RaftServer#removeConfigurationListener(Consumer)}. */
  public void removeConfigurationListener(
      final Consumer<@Nullable RaftConfigurationView> listener) {
    server.removeConfigurationListener(listener);
  }

  /** See {@link RaftServer#configuration()}. */
  public CompletableFuture<@Nullable RaftConfigurationView> configuration() {
    return server.configuration();
  }

  /** See {@link RaftServer#readLeaderConfiguration(MemberId)}. */
  public CompletableFuture<RaftConfigurationView> readLeaderConfiguration(final MemberId through) {
    return server.readLeaderConfiguration(through);
  }

  /** See {@link RaftServer#replicationState()}. */
  public CompletableFuture<List<MemberReplicationState>> replicationState() {
    return server.replicationState();
  }

  @Override
  public void addFailureListener(final FailureListener listener) {
    server.addFailureListener(listener);
  }

  @Override
  public void removeFailureListener(final FailureListener listener) {
    server.removeFailureListener(listener);
  }

  public void removeRoleChangeListener(final RaftRoleChangeListener listener) {
    server.removeRoleChangeListener(listener);
  }

  /**
   * @see io.atomix.raft.impl.RaftContext#addCommitListener(RaftCommitListener)
   */
  public void addCommitListener(final RaftCommitListener commitListener) {
    server.getContext().addCommitListener(commitListener);
  }

  /**
   * @see io.atomix.raft.impl.RaftContext#removeCommitListener(RaftCommitListener)
   */
  public void removeCommitListener(final RaftCommitListener commitListener) {
    server.getContext().removeCommitListener(commitListener);
  }

  /**
   * @see
   *     io.atomix.raft.impl.RaftContext#addCommittedEntryListener(RaftApplicationEntryCommittedPositionListener)
   */
  public void addCommittedEntryListener(
      final RaftApplicationEntryCommittedPositionListener commitListener) {
    server.getContext().addCommittedEntryListener(commitListener);
  }

  /**
   * @see
   *     io.atomix.raft.impl.RaftContext#removeCommittedEntryListener(RaftApplicationEntryCommittedPositionListener)
   */
  public void removeCommittedEntryListener(
      final RaftApplicationEntryCommittedPositionListener commitListener) {
    server.getContext().removeCommittedEntryListener(commitListener);
  }

  /**
   * @see
   *     io.atomix.raft.impl.RaftContext#addSnapshotReplicationListener(SnapshotReplicationListener)
   */
  public void addSnapshotReplicationListener(final SnapshotReplicationListener listener) {
    server.getContext().addSnapshotReplicationListener(listener);
  }

  /**
   * @see
   *     io.atomix.raft.impl.RaftContext#removeSnapshotReplicationListener(SnapshotReplicationListener)
   */
  public void removeSnapshotReplicationListener(final SnapshotReplicationListener listener) {
    server.getContext().removeSnapshotReplicationListener(listener);
  }

  public PersistedSnapshotStore getPersistedSnapshotStore() {
    return persistedSnapshotStore;
  }

  /** Deletes the server. */
  public void delete() {
    try {
      FileUtil.deleteFolderIfExists(partition.dataDirectory().toPath());
    } catch (final IOException e) {
      LOGGER.error("Failed to delete partition: {}", partition, e);
    }
  }

  public Optional<ZeebeLogAppender> getAppender() {
    final RaftRole role = server.getContext().getRaftRole();
    if (role instanceof ZeebeLogAppender) {
      return Optional.of((ZeebeLogAppender) role);
    }

    return Optional.empty();
  }

  /**
   * Registers the broker-supplied barrier the leader uses to freeze/unfreeze the partition's writes
   * during a coordinated leadership transfer. Safe to call from the broker's thread; the barrier
   * takes effect once the Raft thread picks the registration up.
   */
  public void setLeadershipTransferWriteBarrier(final LeadershipTransferWriteBarrier barrier) {
    server.getContext().setLeadershipTransferWriteBarrier(barrier);
  }

  /**
   * Registers the broker-supplied check the leader uses to tell the cluster's rebalancing
   * coordinator from any other node asking it to transfer leadership. The returned future completes
   * once the check has taken effect on the Raft thread.
   */
  public CompletableFuture<Void> setLeadershipTransferCoordinatorCheck(
      final LeadershipTransferCoordinatorCheck check) {
    return server.getContext().setLeadershipTransferCoordinatorCheck(check);
  }

  public Role getRole() {
    return server.getRole();
  }

  public long getTerm() {
    return server.getTerm();
  }

  public MemberId getMemberId() {
    return localMemberId;
  }

  private RaftStorage createRaftStorage() {
    final RaftStorageConfig storageConfig = config.getStorageConfig();
    return RaftStorage.builder(meterRegistry)
        .withPrefix(partition.name())
        .withPartitionId(partition.id().number())
        .withDirectory(partition.dataDirectory())
        .withMaxSegmentSize((int) storageConfig.getSegmentSize())
        .withFlusherFactory(storageConfig.flusherFactory())
        .withFreeDiskSpace(storageConfig.getFreeDiskSpace())
        .withSnapshotStore(persistedSnapshotStore)
        .withJournalIndexDensity(storageConfig.getJournalIndexDensity())
        .withSegmentAllocator(storageConfig.getSegmentAllocator())
        .withSlowFlushThreshold(storageConfig.getSlowFlushThreshold())
        .build();
  }

  private RaftServerCommunicator createServerProtocol() {
    final var partitionId = partition.id().number();
    final var partitionGroup = partition.id().group();

    final var sendingSubject = PARTITION_NAME_FORMAT.formatted(partitionGroup, partitionId);
    final var sendingContext = new RaftMessageContext(sendingSubject);

    final var receivingSubjects =
        partitionGroup.equals(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
                && config.isReceiveOnLegacySubject()
            ? List.of(
                PARTITION_NAME_FORMAT.formatted("raft-partition", partitionId),
                PARTITION_NAME_FORMAT.formatted(partitionGroup, partitionId))
            : List.of(PARTITION_NAME_FORMAT.formatted(partitionGroup, partitionId));
    final var receivingContext = receivingSubjects.stream().map(RaftMessageContext::new).toList();

    return new RaftServerCommunicator(
        sendingContext,
        receivingContext,
        Serializer.using(RaftNamespaces.RAFT_PROTOCOL),
        clusterCommunicator,
        requestTimeout,
        snapshotRequestTimeout,
        configurationChangeTimeout,
        new RaftRequestMetrics(partition.name(), meterRegistry));
  }

  public CompletableFuture<Void> stepDown() {
    return server.stepDown();
  }

  public CompletableFuture<LeadershipTransferResult> handOffLeadershipTo(final MemberId target) {
    return server.handOffLeadershipTo(target);
  }

  public CompletableFuture<Void> disallowCampaigning() {
    return server.disallowCampaigning();
  }

  public CompletableFuture<RaftServer> anoint() {
    return server.anoint();
  }

  public Collection<RaftMember> getMembers() {
    return server.cluster().getMembers();
  }

  public CompletableFuture<SegmentInfo> getTailSegments(final long index) {
    return server.getContext().getTailSegments(index);
  }

  @VisibleForTesting
  public RaftServer getServer() {
    return server;
  }
}
