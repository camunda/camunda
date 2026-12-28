/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.management.BackupService;
import io.camunda.zeebe.backup.management.NoopBackupManager;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator;
import io.camunda.zeebe.backup.management.StreamingBackupSupport;
import io.camunda.zeebe.backup.processing.CheckpointRecordsProcessor;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.broker.backup.upload.ClusterHistorySupplier;
import io.camunda.zeebe.broker.backup.upload.LogUploadService;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.dynamic.config.state.BrokerState;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.SemanticVersion;
import java.time.InstantSource;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BackupServiceTransitionStep implements PartitionTransitionStep {

  /**
   * Caps the streaming backup preparation workers running at once on one partition.
   *
   * <p>Each worker blocks on object store I/O (segment listing pages of up to 1,000 keys, footer
   * reads, {@code awaitReplication}) one request at a time and holds at most one snapshot
   * reservation for an on-demand snapshot upload. A burst of checkpoints therefore uses at most
   * {@code 4} virtual threads, {@code 4} concurrent store requests, and {@code 4} snapshot
   * reservations per led partition; across a broker that is {@code 4 x ledPartitions} workers,
   * while their store requests stay within the store's shared {@code
   * ConcurrencyLimitingObjectStore} permits. Queued preparations hold no thread or permit. Each
   * in-progress backup, including queued ones, can also pin its checkpoint snapshot until it
   * completes, independently of the snapshot uploader's reservation.
   */
  static final int MAX_CONCURRENT_PREPARATIONS = 4;

  /**
   * First release candidate of the first release, 8.11.0-alpha3, whose brokers replay streaming
   * backup confirmations consistently.
   */
  static final SemanticVersion MIN_STREAMING_BACKUP_VERSION =
      new SemanticVersion(8, 11, 0, "alpha3-rc1", null);

  private static final Logger LOG = LoggerFactory.getLogger(BackupServiceTransitionStep.class);

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final BackupManager backupManager = context.getBackupManager();
    if (backupManager != null
        && (shouldInstallOnTransition(targetRole, context.getCurrentRole())
            || targetRole == Role.INACTIVE)) {
      final var closeFuture = backupManager.closeAsync();
      closeFuture.onComplete(
          (ignore, error) -> {
            if (error == null) {
              context.setBackupManager(null);
              context.setCheckpointProcessor(null);
            }
          });
      return closeFuture;
    }
    return CompletableActorFuture.completed(null);
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();

    if (shouldInstallOnTransition(targetRole, context.getCurrentRole())
        || (context.getBackupManager() == null && targetRole != Role.INACTIVE)) {

      final ActorFuture<Void> backupManagerInstalled;

      if (context.getBackupStore() == null) {
        backupManagerInstalled =
            installNoopBackupManager(
                context, "No BackupStore is configured. Backup operations cannot be executed.");
      } else if (targetRole == Role.LEADER) {
        backupManagerInstalled = installBackupManager(context);
      } else {
        backupManagerInstalled =
            installNoopBackupManager(
                context, "Broker is in follower role. Backup operations cannot be executed.");
      }
      backupManagerInstalled.onComplete(
          (ignore, error) -> {
            if (error == null) {
              installCheckpointProcessor(context, context.getBackupManager());
              installed.complete(null);
            } else {
              installed.completeExceptionally(error);
            }
          });

      return installed;
    }

    return context.getConcurrencyControl().createCompletedFuture();
  }

  @Override
  public String getName() {
    return "BackupManager";
  }

  private static ActorFuture<Void> installNoopBackupManager(
      final PartitionTransitionContext context, final String reasonForNoop) {
    final ActorFuture<Void> backupManagerInstalled;
    final var backupManager = new NoopBackupManager(reasonForNoop);
    context.setBackupManager(backupManager);
    backupManagerInstalled = context.getConcurrencyControl().createCompletedFuture();
    return backupManagerInstalled;
  }

  private ActorFuture<Void> installBackupManager(final PartitionTransitionContext context) {
    // Warn: Here we are assuming how and where segment files are stored. Ideally, we can use
    // SegmentedJournal to collect the segment files. But now SegmentedJournal is build inside Raft
    // and there is no easy way to expose it outside without breaking the abstraction. A preferred
    // solution is to build SegmentedJournal outside of Raft and inject it into Raft. This way we
    // can directly access SegmentedJournal here to find the segment files. But we cannot do that
    // now because SegmentedJournal requires some information from RaftContext in its builder. Until
    // we can refactor SegmentedJournal and build it outside of raft, we have to do this in this
    // hacky way.
    final var zeebeDb = context.getZeebeDb();
    final var backupRangeState = new DbBackupRangeState(zeebeDb, zeebeDb.createContext());
    final var checkpointMetadataState =
        new DbCheckpointMetadataState(zeebeDb, zeebeDb.createContext());
    final var streamingSupport = createStreamingBackupSupport(context);

    final var backupManager =
        new BackupService(
            context.getMemberId(),
            context.partitionId(),
            context.getBackupStore(),
            context.getPersistedSnapshotStore(),
            context.getRaftPartition().dataDirectory().toPath(),
            index -> context.getRaftPartition().getServer().getTailSegments(index),
            context.getPartitionTransitionMeterRegistry(),
            context.getLogStream().newLogStreamWriter(),
            backupRangeState,
            checkpointMetadataState,
            streamingSupport);

    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();
    context
        .getActorSchedulingService()
        .submitActor(backupManager, SchedulingHints.ioBound())
        .onComplete(
            (ignore, error) -> {
              if (error == null) {
                context.setBackupManager(backupManager);
                installed.complete(null);
              } else {
                streamingSupport.closeAsync();
                installed.completeExceptionally(error);
              }
            });
    return installed;
  }

  static StreamingBackupSupport createStreamingBackupSupport(
      final PartitionTransitionContext context) {
    final var logUploadInterval =
        context.getBrokerCfg().getData().getBackup().getLogUploadInterval();
    if (logUploadInterval == null && context.getLogUploadService() == null) {
      // Keep metadata.json readable by 8.10, which rejects unknown clusterId and tenantId fields.
      return new StreamingBackupSupport(
          context.getBackupFormatGate(),
          Optional::empty,
          () -> null,
          () -> CompletableFuture.completedFuture(null));
    }

    final var partition = context.partitionId();
    final var historySupplier =
        ClusterHistorySupplier.of(context::getClusterConfigurationService, partition.group());
    // Opened by the first streaming backup, so an unavailable backup store fails that backup
    // instead of the transition to leader.
    final var backupStore = Objects.requireNonNull(context.getBackupStore(), "backupStore");
    final var meterRegistry = context.getPartitionTransitionMeterRegistry();
    final var openTelemetry = context.getOpenTelemetry();
    final var objectStore =
        new LazyLayeredObjectStore(
            context.getPartitionId(),
            () ->
                LayeredObjectStore.open(
                    backupStore, meterRegistry, openTelemetry, partition, "backup-service"));
    final var snapshotArchive = new SnapshotArchive(objectStore, InstantSource.system());
    final BackupFormatGate formatGate = context.getBackupFormatGate();
    final var prepareExecutor =
        new BoundedVirtualThreadExecutor(
            "zeebe-backup-prepare-p" + context.getPartitionId() + "-", MAX_CONCURRENT_PREPARATIONS);
    final var commitAwaiter =
        new RaftCommitAwaiter(context.getRaftPartition().getServer(), prepareExecutor);

    // One coordinator per leadership term (this support's lifetime) keeps its replicated log
    // interval across consecutive backups; it is only rebuilt if the log upload wiring it uses
    // changes.
    final var termCoordinator = new AtomicReference<@Nullable TermCoordinator>();
    return new StreamingBackupSupport(
        formatGate,
        logUploadInterval == null,
        historySupplier,
        () -> {
          final var logUploadService = context.getLogUploadService();
          if (logUploadService == null) {
            return null;
          }
          final var snapshotUploader = context.getSnapshotUploader();
          final var cached = termCoordinator.get();
          if (cached != null
              && cached.logUploadService() == logUploadService
              && cached.snapshotUploader() == snapshotUploader) {
            return cached.coordinator();
          }
          final var coordinator =
              new StreamingBackupCoordinator(
                  context.getPartitionId(),
                  objectStore,
                  snapshotArchive,
                  context.getPersistedSnapshotStore(),
                  historySupplier,
                  context.getUploadProgress(),
                  commitAwaiter,
                  logUploadService::uploadUpTo,
                  snapshotUploader,
                  prepareExecutor);
          termCoordinator.set(new TermCoordinator(logUploadService, snapshotUploader, coordinator));
          return coordinator;
        },
        () -> {
          final var commitAwaiterClosed = commitAwaiter.closeAsync();
          objectStore.close();
          // Closing the executor discards queued tasks, which must still run to signal their exit.
          return commitAwaiterClosed.whenComplete((ignored, error) -> prepareExecutor.close());
        });
  }

  /**
   * Creates the partition's single {@link BackupFormatGate}: new backups use the streaming layout
   * only while this leader runs continuous log uploads and every broker supports the layout. The
   * checkpoint snapshot reservation and the backup service share it, so both make the same choice,
   * and it remembers the broker versions it observed across the partition's leader transitions.
   */
  public static BackupFormatGate streamingBackupFormatGate(
      final PartitionTransitionContext context) {
    final Map<MemberId, String> observedVersions = new ConcurrentHashMap<>();
    return new BackupFormatGate() {
      @Override
      public boolean useNewLayout() {
        return context.getBrokerCfg().getData().getBackup().getLogUploadInterval() != null
            && context.getLogUploadService() != null
            && allReplicasSupport811Records();
      }

      @Override
      public boolean allReplicasSupport811Records() {
        return clusterSupportsStreamingBackups(context, observedVersions);
      }
    };
  }

  /**
   * Guards streaming backup layout activation during rolling upgrades. Brokers older than {@link
   * #MIN_STREAMING_BACKUP_VERSION} replay {@code CONFIRMED_BACKUP} with legacy boundary-only range
   * semantics and ignore {@code CheckpointRecord.contiguousWithBackupPosition}, and the backup
   * format must not change before every broker is upgraded. Streaming layout therefore stays
   * inactive unless every broker of the cluster configuration that has not left the cluster, and
   * every replica of this partition, supports it. An unknown configuration keeps the gate closed.
   *
   * <p>A broker's version is the one it reports in the live topology, recorded in {@code
   * observedVersions}, or else the one recorded when it was last live: a verified upgrade does not
   * end with an outage, so an offline upgraded broker keeps the gate open. A broker never observed
   * live keeps it closed, and brokers that are no longer configured, for example because they left
   * the cluster, are forgotten, so a broker re-added under the same ID must report its version
   * again.
   */
  static boolean clusterSupportsStreamingBackups(
      final PartitionTransitionContext context, final Map<MemberId, String> observedVersions) {
    final var brokerClient = context.getBrokerClient();
    final var topologyManager = brokerClient != null ? brokerClient.getTopologyManager() : null;
    final var configuration =
        topologyManager != null ? topologyManager.getClusterConfiguration() : null;
    if (topologyManager == null || configuration == null || configuration.isUninitialized()) {
      LOG.debug(
          "Deferring streaming backup layout on partition {}: cluster configuration is unknown",
          context.getPartitionId());
      return false;
    }
    final Set<MemberId> brokers = new HashSet<>(context.getRaftPartition().members());
    configuration
        .globalConfiguration()
        .members()
        .forEach(
            (member, state) -> {
              if (state.state() != BrokerState.State.LEFT) {
                brokers.add(member);
              }
            });
    if (brokers.isEmpty()) {
      LOG.debug(
          "Deferring streaming backup layout on partition {}: no configured brokers are known",
          context.getPartitionId());
      return false;
    }
    final Set<String> groups = new LinkedHashSet<>();
    groups.add(context.partitionId().group());
    groups.addAll(configuration.partitionGroups().keySet());
    observedVersions.keySet().retainAll(brokers);
    @Nullable MemberId unsupportedBroker = null;
    @Nullable String unsupportedVersion = null;
    for (final var broker : brokers) {
      final var liveVersion = liveBrokerVersion(topologyManager, groups, broker);
      if (liveVersion != null) {
        observedVersions.put(broker, liveVersion);
      }
      final var version = liveVersion != null ? liveVersion : observedVersions.get(broker);
      if (unsupportedBroker == null && !supportsStreamingBackups(version)) {
        unsupportedBroker = broker;
        unsupportedVersion = version;
      }
    }
    if (unsupportedBroker != null) {
      LOG.debug(
          "Deferring streaming backup layout on partition {}: broker {} reports version {}",
          context.getPartitionId(),
          unsupportedBroker,
          unsupportedVersion);
      return false;
    }
    return true;
  }

  /**
   * The version {@code broker} reports in the live topology of any of {@code groups}, or {@code
   * null} if it is offline: each group's topology only holds the live brokers of that group.
   */
  private static @Nullable String liveBrokerVersion(
      final BrokerTopologyManager topologyManager,
      final Set<String> groups,
      final MemberId broker) {
    final var brokerId = BrokerMemberId.from(broker);
    for (final var group : groups) {
      final var topology = topologyManager.getTopology(group);
      final var version = topology != null ? topology.getBrokerVersion(brokerId) : null;
      if (version != null) {
        return version;
      }
    }
    return null;
  }

  /**
   * Whether a broker version implements the streaming backup confirmation semantics: {@link
   * #MIN_STREAMING_BACKUP_VERSION} and later, comparing alpha and release candidate numbers
   * numerically, and {@code -SNAPSHOT} development builds of the same minor or later. Earlier 8.11
   * alphas do not.
   */
  static boolean supportsStreamingBackups(final @Nullable String version) {
    if (version == null || version.isBlank()) {
      return false;
    }
    final var parsed = SemanticVersion.parse(version);
    if (parsed.isEmpty()) {
      return false;
    }
    final var semanticVersion = parsed.get();
    if (SemanticVersion.ALPHA_AND_RELEASE_CANDIDATE_COMPARATOR.compare(
            semanticVersion, MIN_STREAMING_BACKUP_VERSION)
        >= 0) {
      return true;
    }
    return "SNAPSHOT".equals(semanticVersion.preRelease())
        && semanticVersion.major() == MIN_STREAMING_BACKUP_VERSION.major()
        && semanticVersion.minor() == MIN_STREAMING_BACKUP_VERSION.minor();
  }

  private static void installCheckpointProcessor(
      final PartitionTransitionContext context, final BackupManager backupManager) {
    final var backupCfg = context.getBrokerCfg().getData().getBackup();
    final var checkpointRecordsProcessor =
        new CheckpointRecordsProcessor(
            backupManager,
            context.getPartitionTransitionMeterRegistry(),
            backupCfg.isContinuous(),
            backupCfg.getLogUploadInterval() != null || context.getLogUploadService() != null
                ? context.getUploadProgress()
                : UploadProgress.empty(),
            syncMetadataOnMarker(backupCfg),
            context.getBackupFormatGate());
    context.setCheckpointProcessor(checkpointRecordsProcessor);
  }

  /**
   * Markers are only restorable from continuously uploaded logs, so only then does creating one
   * publish the backup metadata.
   */
  static boolean syncMetadataOnMarker(final BackupCfg backupCfg) {
    return backupCfg.isContinuous() && backupCfg.getLogUploadInterval() != null;
  }

  private boolean shouldInstallOnTransition(final Role newRole, final Role currentRole) {
    return newRole == Role.LEADER
        || (newRole == Role.FOLLOWER && currentRole != Role.CANDIDATE)
        || (newRole == Role.CANDIDATE && currentRole != Role.FOLLOWER);
  }

  private record TermCoordinator(
      LogUploadService logUploadService,
      @Nullable SnapshotUploader snapshotUploader,
      StreamingBackupCoordinator coordinator) {}
}
