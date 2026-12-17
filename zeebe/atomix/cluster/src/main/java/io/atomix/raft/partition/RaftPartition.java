/*
 * Copyright 2017-present Open Networking Foundation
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
package io.atomix.raft.partition;

import static com.google.common.base.MoreObjects.toStringHelper;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.Partition;
import io.atomix.primitive.partition.PartitionManagementService;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.LeadershipTransferResult;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.impl.DefaultRaftServer;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Abstract partition. */
public final class RaftPartition implements Partition, HealthMonitorable {
  public static final String PARTITION_NAME_FORMAT = "%s-partition-%d";
  private static final Logger LOG = LoggerFactory.getLogger(RaftPartition.class);
  private static final String PARTITION_COMPONENT_NAME_FORMAT = "RaftPartition-%d";
  private static final Set<File> STARTING_DIRECTORIES = ConcurrentHashMap.newKeySet();

  private final PartitionId partitionId;
  private final RaftPartitionConfig config;
  private final File dataDirectory;
  private final MeterRegistry meterRegistry;
  private final Set<RaftRoleChangeListener> deferredRoleChangeListeners =
      new CopyOnWriteArraySet<>();
  private final PartitionMetadata partitionMetadata;
  private volatile RaftPartitionServer server;

  public RaftPartition(
      final PartitionMetadata partitionMetadata,
      final RaftPartitionConfig config,
      final File dataDirectory,
      final MeterRegistry meterRegistry) {
    partitionId = partitionMetadata.id();
    this.partitionMetadata = partitionMetadata;
    this.config = config;
    this.dataDirectory = dataDirectory;
    this.meterRegistry = meterRegistry;
  }

  public void addRoleChangeListener(final RaftRoleChangeListener listener) {
    if (server == null) {
      deferredRoleChangeListeners.add(listener);
    } else {
      server.addRoleChangeListener(listener);
    }
  }

  public void removeRoleChangeListener(final RaftRoleChangeListener listener) {
    deferredRoleChangeListeners.remove(listener);
    server.removeRoleChangeListener(listener);
  }

  /**
   * Returns the partition data directory.
   *
   * @return the partition data directory
   */
  public File dataDirectory() {
    return dataDirectory;
  }

  /** Bootstraps a partition in which every member is a voter. */
  public CompletableFuture<RaftPartition> bootstrap(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore) {
    return bootstrap(
        managementService,
        snapshotStore,
        partitionMetadata.members().stream()
            .collect(Collectors.toMap(member -> member, member -> RaftMember.Type.ACTIVE)));
  }

  /**
   * Bootstraps a partition with typed members, so that only some members are voters. Does nothing
   * if the local member is not one of the given members. See {@link
   * io.atomix.raft.RaftServer#bootstrap(Map)}.
   */
  public CompletableFuture<RaftPartition> bootstrap(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore,
      final Map<MemberId, RaftMember.Type> members) {
    if (members.containsKey(managementService.getMembershipService().getLocalMember().id())) {
      return startNewServer(
          managementService, snapshotStore, startedServer -> startedServer.bootstrap(members));
    }
    return CompletableFuture.completedFuture(this);
  }

  /**
   * Joins the partition's replication group as a member of the given type. See {@link
   * io.atomix.raft.RaftServer#join(RaftMember.Type, java.util.Collection)} for the type semantics.
   */
  public CompletableFuture<RaftPartition> join(
      final RaftMember.Type type,
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore) {
    return startNewServer(
        managementService, snapshotStore, startedServer -> startedServer.join(type));
  }

  /**
   * Starts the partition without a configuration, as an inactive member with an incarnation of its
   * own that becomes passive when the leader sends it a configuration with it. See {@link
   * io.atomix.raft.RaftServer#startWithoutConfiguration()}.
   *
   * <p>Like {@link #join}, this fails while a server of this partition's directory exists that has
   * not been closed, as a member without data must not run next to one that has it.
   */
  public CompletableFuture<RaftPartition> startWithoutConfiguration(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore) {
    return startNewServer(
        managementService, snapshotStore, RaftPartitionServer::startWithoutConfiguration);
  }

  /**
   * Replaces the server of the partition with a new one and starts it. It fails at once while a
   * server of the partition's directory is not shut down: creating the new server would already
   * open the files that the running server writes. If the start fails, the new server is stopped
   * and the previous server, if there is one, stays the server of the partition.
   */
  private CompletableFuture<RaftPartition> startNewServer(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore,
      final Function<RaftPartitionServer, CompletableFuture<RaftPartitionServer>> start) {
    final File directory;
    try {
      directory = dataDirectory.getCanonicalFile();
    } catch (final IOException e) {
      return CompletableFuture.failedFuture(e);
    }
    // Cover construction until DefaultRaftServer takes ownership synchronously in start().
    if (!STARTING_DIRECTORIES.add(directory)) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("Already starting a server on " + directory));
    }
    try {
      if (DefaultRaftServer.isDirectoryInUse(directory)) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("A server is still running on " + directory));
      }
      return replaceServer(managementService, snapshotStore, start);
    } finally {
      STARTING_DIRECTORIES.remove(directory);
    }
  }

  private synchronized CompletableFuture<RaftPartition> replaceServer(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore,
      final Function<RaftPartitionServer, CompletableFuture<RaftPartitionServer>> start) {
    final var previous = server;
    initServer(managementService, snapshotStore);
    final var startedServer = server;
    CompletableFuture<RaftPartitionServer> startup;
    try {
      startup = start.apply(startedServer);
    } catch (final RuntimeException e) {
      startup = CompletableFuture.failedFuture(e);
    }
    return startup
        .handle((started, error) -> error)
        .thenCompose(
            error -> {
              if (error == null) {
                return CompletableFuture.completedFuture(this);
              }
              // the failed server holds the directory and its handlers until it is stopped
              return startedServer
                  .stop()
                  .<RaftPartition>handle(
                      (stopped, stopError) -> {
                        synchronized (RaftPartition.this) {
                          // without a previous server, the stopped one stays: the partition is
                          // still asked for its health and its role after a failed start
                          if (server == startedServer && previous != null) {
                            server = previous;
                          }
                        }
                        if (stopError != null) {
                          error.addSuppressed(stopError);
                        }
                        throw error instanceof final CompletionException e
                            ? e
                            : new CompletionException(error);
                      });
            });
  }

  public CompletableFuture<RaftPartition> leave() {
    return server.leave().thenApply(v -> this);
  }

  /**
   * Promotes the local member to an ACTIVE voting member via a leader-forwarded reconfiguration -
   * the second phase of a two-phase join for members that joined as PROMOTABLE and have caught up.
   * See {@link RaftPartitionServer#promoteMember()} for the retry semantics.
   */
  public CompletableFuture<RaftPartition> promoteMember() {
    return server.promoteMember().thenApply(v -> this);
  }

  /**
   * Demotes the local member to a PASSIVE, non-voting member via a leader-forwarded reconfiguration
   * - the first phase of a two-phase leave, so that the subsequent {@link #leave()} commits without
   * the departing member's participation. See {@link RaftPartitionServer#demoteMember()} for the
   * retry semantics.
   */
  public CompletableFuture<RaftPartition> demoteMember() {
    return server.demoteMember().thenApply(v -> this);
  }

  private void initServer(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore) {
    server = createServer(managementService, snapshotStore);

    if (!deferredRoleChangeListeners.isEmpty()) {
      deferredRoleChangeListeners.forEach(server::addRoleChangeListener);
      deferredRoleChangeListeners.clear();
    }
  }

  /** Creates a Raft server. */
  private RaftPartitionServer createServer(
      final PartitionManagementService managementService,
      final ReceivableSnapshotStore snapshotStore) {
    return new RaftPartitionServer(
        this,
        config,
        managementService.getMembershipService().getLocalMember().id(),
        managementService.getMembershipService(),
        managementService.getMessagingService(),
        snapshotStore,
        partitionMetadata,
        meterRegistry);
  }

  /**
   * Returns the partition name.
   *
   * @return the partition name
   */
  public String name() {
    return String.format(PARTITION_NAME_FORMAT, partitionId.group(), partitionId.number());
  }

  @Override
  public String componentName() {
    return String.format(PARTITION_COMPONENT_NAME_FORMAT, partitionId.number());
  }

  @Override
  public HealthReport getHealthReport() {
    // name must be overridden otherwise it equals to name()
    return server.getHealthReport().withName(componentName());
  }

  @Override
  public void addFailureListener(final FailureListener failureListener) {
    server.addFailureListener(failureListener);
  }

  @Override
  public void removeFailureListener(final FailureListener failureListener) {
    server.removeFailureListener(failureListener);
  }

  /** Closes the partition. */
  public CompletableFuture<Void> close() {
    return closeServer()
        .exceptionally(
            error -> {
              LOG.error("Error on shutdown partition: {}.", partitionId, error);
              return null;
            });
  }

  private synchronized CompletableFuture<Void> closeServer() {
    if (server != null) {
      return server.stop();
    }
    return CompletableFuture.completedFuture(null);
  }

  /**
   * Deletes the partition.
   *
   * @return future to be completed once the partition has been deleted
   */
  public CompletableFuture<Void> delete() {
    return server
        .stop()
        .thenRun(
            () -> {
              if (server != null) {
                server.delete();
              }
            });
  }

  @Override
  public String toString() {
    return toStringHelper(this).add("partitionId", id()).toString();
  }

  @Override
  public PartitionId id() {
    return partitionId;
  }

  @Override
  public long term() {
    return server != null ? server.getTerm() : 0;
  }

  @Override
  public Collection<MemberId> members() {
    final var membersFromServer = server != null ? server.getMembers() : null;
    if (membersFromServer != null) {
      // Use members from server if available. This will reflect changes when members leave or join.
      return membersFromServer.stream().map(RaftMember::memberId).collect(Collectors.toSet());
    } else {
      // Fall back to static partition metadata so that we can still get the members of a partition
      // that hasn't been started yet. This is necessary for bootstrap.
      return partitionMetadata != null ? partitionMetadata.members() : Collections.emptyList();
    }
  }

  @Override
  public PartitionMetadata partitionMetadata() {
    return partitionMetadata;
  }

  public Role getRole() {
    return server != null ? server.getRole() : null;
  }

  public RaftPartitionServer getServer() {
    return server;
  }

  public MeterRegistry getMeterRegistry() {
    return meterRegistry;
  }

  public CompletableFuture<Void> stepDown() {
    return server.stepDown();
  }

  /** Hands leadership over to the given member, see {@link RaftServer#handOffLeadershipTo}. */
  public CompletableFuture<LeadershipTransferResult> handOffLeadershipTo(final MemberId target) {
    return server.handOffLeadershipTo(target);
  }

  /**
   * Permanently prevents this partition's server from starting elections, see {@link
   * RaftServer#disallowCampaigning()}.
   */
  public CompletableFuture<Void> disallowCampaigning() {
    return server.disallowCampaigning();
  }

  /**
   * Step down for leader balancing. Only steps down if priority election is enabled.
   *
   * @return a future that completes when the step down is complete, or completes immediately if
   *     priority election is not enabled or server is not available
   */
  public CompletableFuture<Void> stepDownForLeaderBalancing() {
    if (server != null && config.isPriorityElectionEnabled()) {
      return server.stepDown();
    } else {
      return CompletableFuture.completedFuture(null);
    }
  }

  public CompletableFuture<Void> stop() {
    return server.stop();
  }

  public RaftPartitionConfig getPartitionConfig() {
    return config;
  }
}
