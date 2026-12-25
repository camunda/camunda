/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static io.camunda.zeebe.util.Unit.unit;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.primitive.partition.impl.DefaultPartitionManagementService;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.PartitionRaftListener;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServices;
import io.camunda.zeebe.broker.exporter.ExporterHistoryPurger;
import io.camunda.zeebe.broker.exporter.repo.ExporterLoadException;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.partitioning.scaling.BrokerClientPartitionScalingExecutor;
import io.camunda.zeebe.broker.partitioning.startup.PartitionStartupContext;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory;
import io.camunda.zeebe.broker.partitioning.startup.ZeebePartitionFactory;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.system.partitions.impl.steps.TenantBackupStore;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbResources;
import io.camunda.zeebe.dynamic.config.changes.PartitionChangeExecutor;
import io.camunda.zeebe.dynamic.config.changes.PartitionScalingChangeExecutor;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.ExportingState;
import io.camunda.zeebe.dynamic.config.state.RoutingState;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.ActorFutureCollector;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.startup.StartupProcessShutdownException;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.health.HealthStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PartitionManagerImpl
    implements PartitionManager, PartitionChangeExecutor, PartitionScalingChangeExecutor {

  static final Duration DEFAULT_BACKUP_CLEANUP_TIMEOUT = Duration.ofSeconds(15);
  private static final Logger LOGGER = LoggerFactory.getLogger(PartitionManagerImpl.class);

  private final String partitionGroup;
  private final ConcurrencyControl concurrencyControl;
  private final ActorSchedulingService actorSchedulingService;
  private final ClusterConfigurationService clusterConfigurationService;
  private final ClusterMembershipService membershipService;
  private final TopologyManagerImpl topologyManager;
  private final BrokerHealthCheckService healthCheckService;
  private final Map<Integer, Partition> partitions = new ConcurrentHashMap<>();
  private volatile boolean stopped = false;
  private final DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private final BrokerClient brokerClient;
  private final DefaultPartitionManagementService managementService;
  private final BrokerCfg brokerCfg;
  private final ZeebePartitionFactory zeebePartitionFactory;
  private final RaftPartitionFactory raftPartitionFactory;
  private final MeterRegistry brokerMeterRegistry;
  private final PartitionScalingChangeExecutor scalingExecutor;
  private final AtomixServerTransport gatewayBrokerTransport;
  private final ExporterRepository exporterRepository;
  private final ExporterHistoryPurger exporterHistoryPurger;
  private final TenantBackupStore tenantBackupStore;
  private final BackupCompressor backupCompressor;
  private final Duration backupCleanupTimeout;

  public PartitionManagerImpl(
      final String partitionGroup,
      final ConcurrencyControl concurrencyControl,
      final PhysicalTenantActorSchedulers tenantActorSchedulers,
      final BrokerCfg brokerCfg,
      final BrokerInfo localBroker,
      final ClusterServices clusterServices,
      final BrokerHealthCheckService healthCheckService,
      final DiskSpaceUsageMonitor diskSpaceUsageMonitor,
      final List<PartitionListener> partitionListeners,
      final List<PartitionRaftListener> partitionRaftListeners,
      final ExporterRepository exporterRepository,
      final AtomixServerTransport gatewayBrokerTransport,
      final JobStreamer jobStreamer,
      final ClusterConfigurationService clusterConfigurationService,
      final MeterRegistry meterRegistry,
      final OpenTelemetry openTelemetry,
      final BrokerClient brokerClient,
      final RocksDbResources rocksDbResources,
      final TenantBackupStore tenantBackupStore,
      final BackupCompressionBudget backupCompressionBudget,
      final BackupReadRateLimiter backupReadRateLimiter,
      final Duration backupCleanupTimeout,
      final EngineSecurityConfig securityConfig,
      final SearchClientsProxy searchClientsProxy,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter,
      final FeatureFlags featureFlags,
      final SecretStoreRegistry secretStoreRegistry,
      final ClusterBehaviorTracker clusterBehaviorTracker,
      final EngineFactory engineFactory,
      final FanoutFactory hubFanoutFactory,
      final TopologyManagerImpl topologyManager) {
    this.partitionGroup = partitionGroup;
    this.concurrencyControl = concurrencyControl;
    // the scheduler of the tenant is created when its first partition actor is submitted
    actorSchedulingService = tenantActorSchedulers.schedulingService(partitionGroup);
    this.clusterConfigurationService = clusterConfigurationService;
    membershipService = clusterServices.getMembershipService();
    this.topologyManager = topologyManager;
    this.brokerCfg = brokerCfg;
    this.healthCheckService = healthCheckService;
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
    this.brokerClient = brokerClient;
    this.gatewayBrokerTransport = gatewayBrokerTransport;
    scalingExecutor =
        new BrokerClientPartitionScalingExecutor(partitionGroup, brokerClient, concurrencyControl);
    brokerMeterRegistry = meterRegistry;
    this.exporterRepository = exporterRepository;
    exporterHistoryPurger =
        new ExporterHistoryPurger(partitionGroup, exporterRepository, meterRegistry);

    final List<PartitionListener> listeners = new ArrayList<>(partitionListeners);
    listeners.add(topologyManager);

    this.tenantBackupStore = Objects.requireNonNull(tenantBackupStore, "tenantBackupStore");
    // Compressor threads join the tenant's dedicated pool group, looked up per thread because the
    // pool only exists once the first partition actor is submitted; with the shared scheduler
    // there is no group. Each tenant may use up to the whole broker-wide budget (max(1, cpus/4)),
    // which still caps compression across all tenants, and idle compressors shrink to 0 threads.
    backupCompressor =
        BackupCompressor.create(
            backupCompressionBudget,
            () -> tenantActorSchedulers.threadGroupOf(partitionGroup).orElse(null),
            backupCompressionBudget.maxConcurrency(),
            "backup-compressor-" + partitionGroup + "-");
    this.backupCleanupTimeout =
        Objects.requireNonNull(backupCleanupTimeout, "backupCleanupTimeout");

    zeebePartitionFactory =
        new ZeebePartitionFactory(
            actorSchedulingService,
            brokerCfg,
            localBroker,
            brokerClient,
            clusterServices,
            exporterRepository,
            diskSpaceUsageMonitor,
            gatewayBrokerTransport,
            jobStreamer,
            listeners,
            partitionRaftListeners,
            topologyManager,
            featureFlags,
            securityConfig,
            searchClientsProxy != null
                ? searchClientsProxy.withPhysicalTenant(partitionGroup)
                : null,
            brokerRequestAuthorizationConverter,
            clusterConfigurationService,
            rocksDbResources,
            this.tenantBackupStore,
            backupCompressor,
            Objects.requireNonNull(backupReadRateLimiter, "backupReadRateLimiter"),
            secretStoreRegistry,
            clusterBehaviorTracker,
            engineFactory,
            hubFanoutFactory,
            openTelemetry,
            tenantActorSchedulers.scheduledExecutorFactory(partitionGroup));
    managementService =
        new DefaultPartitionManagementService(
            clusterServices.getMembershipService(), clusterServices.getCommunicationService());
    raftPartitionFactory =
        new RaftPartitionFactory(
            brokerCfg, () -> tenantActorSchedulers.threadGroupOf(partitionGroup));
    RocksDbSharedCacheMetrics.registerAllocationStrategy(
        brokerMeterRegistry,
        brokerCfg.getExperimental().getRocksdb().getMemoryAllocationStrategy());
  }

  private ActorFuture<Void> bootstrapPartition(
      final PartitionMetadata partitionMetadata,
      final DynamicPartitionConfig initialPartitionConfig,
      final boolean initializeFromSnapshot) {
    final var id = partitionMetadata.id().number();
    final var partition =
        registerPartition(
            id,
            Partition.bootstrapping(
                startupContext(partitionMetadata, initialPartitionConfig, initializeFromSnapshot)));
    if (partition == null) {
      return CompletableActorFuture.completedExceptionally(new PartitionAlreadyExistsException(id));
    }
    return startPartition(id, partition);
  }

  private ActorFuture<Void> joinPartition(
      final PartitionMetadata partitionMetadata,
      final DynamicPartitionConfig initialPartitionConfig,
      final RaftMember.Type joinMemberType) {
    final var id = partitionMetadata.id().number();
    final var context = startupContext(partitionMetadata, initialPartitionConfig, false);
    context.joinMemberType(joinMemberType);
    final var partition = registerPartition(id, Partition.joining(context));
    if (partition == null) {
      return CompletableActorFuture.completedExceptionally(
          new IllegalStateException(String.format("Partition %d already exists", id)));
    }

    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(() -> startPartition(id, partition).onComplete(result));
    return result;
  }

  private PartitionStartupContext startupContext(
      final PartitionMetadata partitionMetadata,
      final DynamicPartitionConfig initialPartitionConfig,
      final boolean initializeFromSnapshot) {
    return new PartitionStartupContext(
        actorSchedulingService,
        concurrencyControl,
        topologyManager,
        diskSpaceUsageMonitor,
        healthCheckService,
        managementService,
        partitionMetadata,
        raftPartitionFactory,
        zeebePartitionFactory,
        brokerCfg,
        initialPartitionConfig,
        initializeFromSnapshot,
        brokerMeterRegistry,
        brokerClient,
        gatewayBrokerTransport);
  }

  /**
   * Registers the partition in the local registry.
   *
   * @return the registered partition, or null when a partition with the same id is already
   *     registered
   */
  private @Nullable Partition registerPartition(final int partitionId, final Partition partition) {
    return partitions.putIfAbsent(partitionId, partition) == null ? partition : null;
  }

  private ActorFuture<Void> startPartition(final int partitionId, final Partition partition) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.runOnCompletion(
        partition.start(), (started, error) -> completePartitionStart(partitionId, error, result));
    return result;
  }

  private void completePartitionStart(
      final int partitionId, final Throwable error, final ActorFuture<Void> future) {

    if (error == null) {
      LOGGER.info("Started partition {}", partitionId);
      future.complete(null);
      return;
    }

    // If Partition start was not complete due to a shutdown being called
    // during the startup process, then this shouldn't be logged as an error
    if (error instanceof StartupProcessShutdownException) {
      LOGGER.warn("Aborting startup of partition {}", partitionId, error);
    } else {
      LOGGER.error(
          "Failed to start partition {}, removing partition and shutting down already started steps",
          partitionId,
          error);
      stopFailedPartition(partitionId, error);
    }

    future.completeExceptionally(error);
  }

  private void stopFailedPartition(final int partitionId, final Throwable error) {
    final var removed = partitions.remove(partitionId);
    if (removed == null) {
      return;
    }
    concurrencyControl.runOnCompletion(
        removed.stop(),
        (stopped, stopError) -> {
          topologyManager.onHealthChanged(partitionId, HealthStatus.DEAD);
          if (stopError != null) {
            LOGGER.error(
                "Partition {} already failed during startup, now shutdown failed too",
                partitionId,
                error);
          }
        });
  }

  @Override
  public String toString() {
    return "PartitionManagerImpl{partitions=" + partitions + '}';
  }

  @VisibleForTesting
  BackupCompressor backupCompressor() {
    return backupCompressor;
  }

  @VisibleForTesting
  void registerPartitionForTesting(final int partitionId, final Partition partition) {
    partitions.put(partitionId, partition);
  }

  @Override
  public RaftPartition getRaftPartition(final int partitionId) {
    final var partition = partitions.get(partitionId);
    return partition == null ? null : partition.raftPartition();
  }

  @Override
  public Collection<RaftPartition> getRaftPartitions() {
    return partitions.values().stream()
        .map(Partition::raftPartition)
        // raftPartition may be null before the partition is fully started
        .filter(Objects::nonNull)
        .toList();
  }

  @Override
  public Collection<ZeebePartition> getZeebePartitions() {
    return partitions.values().stream()
        .map(Partition::zeebePartition)
        // zeebePartition may be null before the partition is fully started
        .filter(Objects::nonNull)
        .toList();
  }

  @Override
  public ActorFuture<Void> start() {
    return clusterConfigurationService
        .getLatestClusterConfiguration()
        .andThen(this::startPartitions, concurrencyControl);
  }

  @Override
  public ActorFuture<Void> stop() {
    stopped = true;
    clusterConfigurationService.removePartitionChangeExecutor(partitionGroup);

    final var result = concurrencyControl.<Void>createFuture();
    final var stop =
        partitions.values().stream()
            .map(Partition::stop)
            .collect(new ActorFutureCollector<>(concurrencyControl));
    concurrencyControl.runOnCompletion(
        stop,
        (ok, error) -> {
          if (error != null) {
            LOGGER.error("Failed to stop partitions", error);
          } else {
            partitions.clear();
          }
          // Close the tenant's shared backup store and its backup compressor even if stopping a
          // partition failed so neither HTTP clients nor compressor threads leak, bounding the wait
          // so a stalled store teardown cannot hang broker/tenant shutdown.
          CompletableFuture.allOf(
                  tenantBackupStore
                      .closeAsync()
                      .exceptionallyAsync(
                          closeErr -> {
                            LOGGER.warn(
                                "Failed to close shared backup store for physical tenant '{}'",
                                partitionGroup,
                                closeErr);
                            return null;
                          },
                          concurrencyControl::run),
                  // close() blocks until running compressions exit, so keep it off the actor
                  CompletableFuture.runAsync(
                      backupCompressor::close, runnable -> Thread.ofVirtual().start(runnable)))
              .orTimeout(backupCleanupTimeout.toMillis(), TimeUnit.MILLISECONDS)
              .exceptionallyAsync(
                  timeoutErr -> {
                    LOGGER.warn(
                        "Timed out after {} closing backup resources for physical tenant '{}'",
                        backupCleanupTimeout,
                        partitionGroup,
                        timeoutErr);
                    return null;
                  },
                  concurrencyControl::run)
              .whenCompleteAsync(
                  (ignored, ignoredErr) -> {
                    if (error != null) {
                      result.completeExceptionally(error);
                    } else {
                      result.complete(null);
                    }
                  },
                  concurrencyControl::run);
        });
    return result;
  }

  private ActorFuture<Void> startPartitions(final CurrentClusterConfiguration configuration) {
    if (stopped) {
      LOGGER.info(
          "Not starting the partitions of partition group {}, the manager was stopped",
          partitionGroup);
      return CompletableActorFuture.completed();
    }
    final var localMemberId = localMemberId();
    final var memberPartitions = localPartitions(configuration);

    healthCheckService.registerBootstrapPartitions(partitionGroup, memberPartitions);
    clusterConfigurationService.registerPartitionChangeExecutors(partitionGroup, this, this);

    final var result = concurrencyControl.<Void>createFuture();
    final var started =
        memberPartitions.stream()
            .map(
                partitionMetadata -> {
                  final var partitionConfig =
                      configuration
                          .partitionGroup(partitionGroup)
                          .members()
                          .get(localMemberId)
                          .getPartition(partitionMetadata.id().number())
                          .config();
                  return bootstrapPartition(partitionMetadata, partitionConfig, false);
                })
            .collect(new ActorFutureCollector<>(concurrencyControl));
    concurrencyControl.runOnCompletion(
        started,
        (ok, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
          } else {
            result.complete(null);
          }
        });
    return result;
  }

  @Override
  public ActorFuture<Void> join(
      final int partitionId,
      final Map<MemberId, Integer> membersWithPriority,
      final DynamicPartitionConfig partitionConfig,
      final boolean asLearner) {
    final int targetPriority = Collections.max(membersWithPriority.values());

    final var members = membersWithPriority.keySet();
    final var primaries =
        membersWithPriority.entrySet().stream()
            .filter(entry -> entry.getValue() == targetPriority)
            .map(Entry::getKey)
            .toList();

    MemberId primary = null;
    if (primaries.size() == 1) {
      primary = primaries.get(0);
    }

    final var partitionMetadata =
        new PartitionMetadata(
            new PartitionId(partitionGroup, partitionId),
            members,
            membersWithPriority,
            targetPriority,
            primary);

    // A learner is replicated to but part of no quorum, so the join never makes a quorum depend on
    // this empty-log member; the promote operation that follows makes it a voting member once it
    // has caught up. Only operations from before two-phase joins existed join as a voting member.
    final var joinMemberType = asLearner ? RaftMember.Type.PROMOTABLE : RaftMember.Type.ACTIVE;
    return joinPartition(partitionMetadata, partitionConfig, joinMemberType);
  }

  @Override
  public ActorFuture<Void> leave(final int partitionId) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          final var partition = partitions.get(partitionId);
          if (partition == null) {
            result.completeExceptionally(
                new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
            return;
          }
          LOGGER.info("Leaving partition {}", partitionId);
          concurrencyControl.runOnCompletion(
              // a leave deletes the partition's files, so wait for backups still reading them
              partition.leave(() -> tenantBackupStore.awaitSaves(partitionId)),
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }

                partitions.remove(partitionId);
                LOGGER.info("Left partition {}", partitionId);
                if (partitions.isEmpty() && !stopped) {
                  // Release the tenant's shared BackupStore once all local partitions have left so
                  // HTTP clients/Netty pools do not linger; a later join lazily recreates it.
                  tenantBackupStore
                      .releaseAsync()
                      .orTimeout(backupCleanupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                      .whenCompleteAsync(
                          (ignored, releaseErr) -> {
                            if (releaseErr != null) {
                              LOGGER.warn(
                                  "Failed to release shared backup store for physical tenant '{}' after last partition left",
                                  partitionGroup,
                                  releaseErr);
                            }
                            result.complete(null);
                          },
                          concurrencyControl::run);
                  return;
                }
                result.complete(null);
              });
        });
    return result;
  }

  @Override
  public ActorFuture<Void> promote(final int partitionId) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          final var partition = partitions.get(partitionId);
          if (partition == null) {
            result.completeExceptionally(
                new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
            return;
          }
          LOGGER.info("Promoting member to a voting member of partition {}", partitionId);
          concurrencyControl.runOnCompletion(
              partition.promoteMember(),
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }
                LOGGER.info("Promoted member to a voting member of partition {}", partitionId);
                result.complete(null);
              });
        });
    return result;
  }

  @Override
  public ActorFuture<Void> demote(final int partitionId) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          final var partition = partitions.get(partitionId);
          if (partition == null) {
            result.completeExceptionally(
                new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
            return;
          }
          LOGGER.info("Demoting member to a non-voting member of partition {}", partitionId);
          concurrencyControl.runOnCompletion(
              partition.demoteMember(),
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }
                LOGGER.info("Demoted member to a non-voting member of partition {}", partitionId);
                result.complete(null);
              });
        });
    return result;
  }

  @Override
  public ActorFuture<Void> bootstrap(
      final int partitionId,
      final int priority,
      final DynamicPartitionConfig partitionConfig,
      final boolean initializeFromSnapshot) {
    final int targetPriority = priority;

    final MemberId localMember = managementService.getMembershipService().getLocalMember().id();
    final var members = Set.of(localMember);

    final MemberId primary = localMember;

    final var partitionMetadata =
        new PartitionMetadata(
            new PartitionId(partitionGroup, partitionId),
            members,
            Map.of(localMember, targetPriority),
            targetPriority,
            primary);

    final ActorFuture<Void> future = concurrencyControl.createFuture();

    concurrencyControl.run(
        () ->
            bootstrapPartition(partitionMetadata, partitionConfig, initializeFromSnapshot)
                .onComplete(future));
    if (!initializeFromSnapshot) {
      return future;
    }
    return future
        .andThen(ignored -> notifyPartitionBootstrapped(partitionId), concurrencyControl)
        .andThen(
            (ignored, error) -> {
              if (error != null) {
                if (error instanceof PartitionAlreadyExistsException) {
                  return CompletableActorFuture.completedExceptionally(error);
                } else {
                  // bootstrap has failed, let's stop and return the error.
                  return stopPartition(partitionId)
                      .andThen(
                          none -> CompletableActorFuture.completedExceptionally(error),
                          concurrencyControl);
                }
              } else {
                return CompletableActorFuture.completed();
              }
            },
            concurrencyControl);
  }

  @Override
  public ActorFuture<Void> reconfigurePriority(final int partitionId, final int newPriority) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          final var partition = partitions.get(partitionId);
          if (partition == null) {
            result.completeExceptionally(
                new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
            return;
          }
          LOGGER.info("Reconfiguring priority of partition {} to {}", partitionId, newPriority);
          concurrencyControl.runOnCompletion(
              partition.reconfigurePriority(newPriority),
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }

                LOGGER.info(
                    "Reconfigured priority of partition {} to {}", partitionId, newPriority);
                result.complete(null);
              });
        });

    return result;
  }

  @Override
  public ActorFuture<Void> forceReconfigure(
      final int partitionId, final Collection<MemberId> members) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          final var partition = partitions.get(partitionId);
          if (partition == null) {
            result.completeExceptionally(
                new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
            return;
          }
          LOGGER.info("Force reconfiguring partition {} with members {}", partitionId, members);
          concurrencyControl.runOnCompletion(
              partition.forceReconfigure(members),
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }

                LOGGER.info(
                    "Force reconfigured partition {} with members {}", partitionId, members);
                result.complete(null);
              });
        });
    return result;
  }

  @Override
  public ActorFuture<Void> disableExporter(final int partitionId, final String exporterId) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(() -> disableExporter(partitionId, exporterId, result));
    return result;
  }

  @Override
  public ActorFuture<Void> deleteExporter(final int partitionId, final String exporterId) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(() -> deleteExporter(partitionId, exporterId, result));
    return result;
  }

  @Override
  public ActorFuture<Void> enableExporter(
      final int partitionId,
      final String exporterId,
      final long metadataVersion,
      final String initializeFrom) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> enableExporter(partitionId, exporterId, metadataVersion, initializeFrom, result));
    return result;
  }

  @Override
  public ActorFuture<Void> restartExporter(
      final String exporterId, final Map<String, Object> args) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          try {
            exporterRepository.replaceArguments(exporterId, args);
          } catch (final ExporterLoadException e) {
            result.completeExceptionally(e);
            return;
          }
          LOGGER.debug("Restarting exporter {} with new arguments", exporterId);
          partitions.values().stream()
              .map(Partition::zeebePartition)
              .filter(Objects::nonNull)
              .map(partition -> partition.restartExporter(exporterId))
              .collect(new ActorFutureCollector<Void>(concurrencyControl))
              .onComplete(
                  (ignored, error) -> {
                    if (error != null) {
                      LOGGER.warn(
                          "Failed to restart exporter {} on some partitions; they use the new arguments when they next open it",
                          exporterId,
                          error);
                    }
                    result.complete(null);
                  });
        });
    return result;
  }

  @Override
  public ActorFuture<Void> setExportingState(final ExportingState exportingState) {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () ->
            partitions.keySet().stream()
                .map(partitionId -> setExportingState(partitionId, exportingState))
                .collect(new ActorFutureCollector<Void>(concurrencyControl))
                .thenAccept(ignored -> unit())
                .onComplete(result));
    return result;
  }

  @Override
  public ActorFuture<Void> deleteHistory() {
    final var result = concurrencyControl.<Void>createFuture();
    concurrencyControl.run(
        () -> {
          try {
            exporterHistoryPurger.purgeAll();
            result.complete(null);
          } catch (final Exception e) {
            result.completeExceptionally(e);
          }
        });
    return result;
  }

  private ActorFuture<Void> setExportingState(
      final int partitionId, final ExportingState exportingState) {
    final var partition = partitions.get(partitionId);
    if (partition == null) {
      return CompletableActorFuture.completedExceptionally(
          new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
    }

    if (partition.zeebePartition() == null) {
      return CompletableActorFuture.completedExceptionally(
          new IllegalArgumentException(
              "Expected to set exporting state on partition %s, but zeebePartition is not ready"
                  .formatted(partitionId)));
    }
    LOGGER.trace("Setting exporting state {} on partition {}", exportingState, partitionId);
    return partition.zeebePartition().setExportingState(exportingState);
  }

  private void disableExporter(
      final int partitionId, final String exporterId, final ActorFuture<Void> result) {
    final var partition = partitions.get(partitionId);
    if (partition == null) {
      result.completeExceptionally(
          new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
      return;
    }

    if (partition.zeebePartition() == null) {
      result.completeExceptionally(
          new IllegalArgumentException(
              "Expected to disable exporter on partition %s, but zeebePartition is not ready"
                  .formatted(partitionId)));
      return;
    }
    LOGGER.trace("Disabling exporter {} on partition {}", exporterId, partitionId);
    concurrencyControl.runOnCompletion(
        partition.zeebePartition().disableExporter(exporterId),
        (ok, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
            return;
          }

          LOGGER.info("Disabled exporter {} on partition {}", exporterId, partitionId);
          result.complete(null);
        });
  }

  private void deleteExporter(
      final int partitionId, final String exporterId, final ActorFuture<Void> result) {
    final var partition = partitions.get(partitionId);
    if (partition == null) {
      result.completeExceptionally(
          new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
      return;
    }

    if (partition.zeebePartition() == null) {
      result.completeExceptionally(
          new IllegalArgumentException(
              "Expected to delete exporter on partition %s, but zeebePartition is not ready"
                  .formatted(partitionId)));
      return;
    }
    LOGGER.trace("Deleting exporter {} on partition {}", exporterId, partitionId);
    concurrencyControl.runOnCompletion(
        partition.zeebePartition().deleteExporter(exporterId),
        (ok, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
            return;
          }

          LOGGER.info("Delete exporter {} on partition {}", exporterId, partitionId);
          result.complete(null);
        });
  }

  private void enableExporter(
      final int partitionId,
      final String exporterId,
      final long metadataVersion,
      final String initializeFrom,
      final ActorFuture<Void> result) {
    final var partition = partitions.get(partitionId);
    if (partition == null) {
      result.completeExceptionally(
          new IllegalArgumentException("No partition with id %s".formatted(partitionId)));
      return;
    }

    if (partition.zeebePartition() == null) {
      result.completeExceptionally(
          new IllegalArgumentException(
              "Expected to enable exporter on partition %s, but zeebePartition is not ready"
                  .formatted(partitionId)));
      return;
    }
    LOGGER.trace(
        "Enabling exporter {} on partition {} with metadata version {} and initializing from {}",
        exporterId,
        partitionId,
        metadataVersion,
        initializeFrom);
    concurrencyControl.runOnCompletion(
        partition.zeebePartition().enableExporter(exporterId, metadataVersion, initializeFrom),
        (ok, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
            return;
          }

          LOGGER.info(
              "Enabled exporter {} on partition {} with metadata version {} and initializing from {}",
              exporterId,
              partitionId,
              metadataVersion,
              initializeFrom);
          result.complete(null);
        });
  }

  @Override
  public ActorFuture<Void> initiateScaleUp(final int desiredPartitionCount) {
    return scalingExecutor.initiateScaleUp(desiredPartitionCount);
  }

  @Override
  public ActorFuture<Void> awaitRedistributionCompletion(
      final int desiredPartitionCount,
      final Set<Integer> redistributedPartitions,
      final Duration timeout) {
    return scalingExecutor.awaitRedistributionCompletion(
        desiredPartitionCount, redistributedPartitions, timeout);
  }

  @Override
  public ActorFuture<Void> notifyPartitionBootstrapped(final int partitionId) {
    return scalingExecutor.notifyPartitionBootstrapped(partitionId);
  }

  @Override
  public ActorFuture<RoutingState> getRoutingState() {
    return scalingExecutor.getRoutingState();
  }

  private ActorFuture<Void> stopPartition(final int partitionId) {
    final var partition = partitions.get(partitionId);
    if (partition != null) {
      return partition
          .stop()
          .thenApply(
              ignored -> {
                partitions.remove(partitionId);
                return null;
              },
              concurrencyControl);
    } else {
      return CompletableActorFuture.completed();
    }
  }

  private MemberId localMemberId() {
    return membershipService.getLocalMember().id();
  }

  /** The partitions of this group that the local broker holds in the given configuration. */
  private List<PartitionMetadata> localPartitions(final CurrentClusterConfiguration configuration) {
    final var localMemberId = localMemberId();
    return ClusterConfigurationService.partitionDistributionOf(configuration, partitionGroup)
        .partitions()
        .stream()
        .filter(p -> p.members().contains(localMemberId))
        .toList();
  }

  public final class PartitionAlreadyExistsException extends RuntimeException {

    PartitionAlreadyExistsException(final int partitionId) {
      super("Partition with id %d already exists".formatted(partitionId));
    }
  }
}
