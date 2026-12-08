/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.db.rdbms.sql.ExporterPositionMapper;
import io.camunda.db.rdbms.write.domain.ExporterPositionModel;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory;
import io.camunda.zeebe.broker.partitioning.topology.PartitionDistribution;
import io.camunda.zeebe.broker.partitioning.topology.StaticConfigurationGenerator;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.db.impl.rocksdb.ChecksumProviderRocksDBImpl;
import io.camunda.zeebe.dynamic.config.ClusterConfigurationInitializer.StaticInitializer;
import io.camunda.zeebe.dynamic.config.ClusterConfigurationManagerService;
import io.camunda.zeebe.dynamic.config.PersistedClusterConfiguration;
import io.camunda.zeebe.dynamic.config.serializer.ProtoBufSerializer;
import io.camunda.zeebe.dynamic.config.state.ClusterChangePlan;
import io.camunda.zeebe.dynamic.config.state.ClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.ClusterConfigurationChangeOperation.UpdateRoutingState;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator;
import io.camunda.zeebe.restore.RestoreFailure.BackupStoreFailure;
import io.camunda.zeebe.restore.RestoreFailure.InvalidArgument;
import io.camunda.zeebe.restore.RestoreFailure.InvalidState;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.RestorePointResolver.RestorableBackups;
import io.camunda.zeebe.util.CloseableSilently;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.MicrometerUtil.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@NullMarked
public class RestoreManager implements CloseableSilently {
  private static final Logger LOG = LoggerFactory.getLogger(RestoreManager.class);
  private final BrokerCfg configuration;
  private final BackupStore backupStore;
  private final MeterRegistry meterRegistry;
  @Nullable private final ExporterPositionMapper exporterPositionMapper;
  private final ExecutorService executor;

  @VisibleForTesting
  RestoreManager(
      final BrokerCfg configuration,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry) {
    this(configuration, backupStore, null, meterRegistry);
  }

  public RestoreManager(
      final BrokerCfg configuration,
      final BackupStore backupStore,
      @Nullable final ExporterPositionMapper exporterPositionMapper,
      final MeterRegistry meterRegistry) {
    this.configuration = configuration;
    this.backupStore = backupStore;
    this.exporterPositionMapper = exporterPositionMapper;
    this.meterRegistry = meterRegistry;
    executor =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("zeebe-restore-", 0).factory());
  }

  public void restore(
      final long backupId, final boolean validateConfig, final List<String> ignoreFilesInTarget)
      throws IOException, ExecutionException, InterruptedException {
    restore(new long[] {backupId}, validateConfig, ignoreFilesInTarget);
  }

  public void restore(
      @Nullable final Instant from,
      @Nullable final Instant to,
      final boolean validateConfig,
      final List<String> ignoreFilesInTarget)
      throws IOException, ExecutionException, InterruptedException {
    // Data folder is verified separately, so that we can fail fast rather than loading metadata
    // and then verifying the data folder is not empty.
    // Doing it as soon as possible shortens the time to find out about this, helping to achieve
    // lower RTO
    verifyDataFolderIsEmpty(Path.of(configuration.getData().getDirectory()), ignoreFilesInTarget);
    restore(resolveBackups(from, to), validateConfig, ignoreFilesInTarget);
  }

  private void restore(
      final long[] backupIds, final boolean validateConfig, final List<String> ignoreFilesInTarget)
      throws IOException, ExecutionException, InterruptedException {
    verifyDataFolderIsEmpty(Path.of(configuration.getData().getDirectory()), ignoreFilesInTarget);
    restore(resolveBackups(backupIds), validateConfig, ignoreFilesInTarget);
  }

  /**
   * Resolves the backups to restore each partition from, without touching any data. The partitions
   * are those of the latest backup, which can be fewer than are configured when the cluster was
   * scaled up since the backup was taken.
   *
   * @param backupIds the backup IDs to use for all partitions
   * @return what each partition is restored from, by partition id
   */
  public Map<Integer, PartitionRestore> resolveBackups(final long[] backupIds) {
    final var latestBackupId =
        Arrays.stream(backupIds)
            .max()
            .orElseThrow(() -> new InvalidArgument("No backup ID specified"));
    final var partitionCount = backupPartitionCount(latestBackupId);
    final var restore = PartitionRestore.ofBackups(backupIds);
    return IntStream.rangeClosed(1, partitionCount)
        .boxed()
        .collect(Collectors.toMap(partition -> partition, partition -> restore));
  }

  /**
   * Resolves the backups to restore each partition from in the given time range, without touching
   * any data. With RDBMS as secondary storage, the partitions are those the RDBMS holds exported
   * positions for, which have to be the partitions of the last backups restored.
   *
   * @return what each partition is restored from, by partition id
   */
  public Map<Integer, PartitionRestore> resolveBackups(
      @Nullable final Instant from, @Nullable final Instant to) {
    if (exporterPositionMapper == null) {
      if (from == null) {
        throw new InvalidArgument(
            "Expected `from` to not be null, but got <null>. When the restore is not using a RDBMS as secondary storage, `from` parameter is required");
      }
      return resolveTimeRangeBackups(from, to);
    } else {
      return resolveRdbmsBackups(from, to);
    }
  }

  private Map<Integer, PartitionRestore> resolveRdbmsBackups(
      @Nullable final Instant from, @Nullable final Instant to) {
    final var exportedPositions =
        exportedPositions(configuration.getCluster().getPartitionsCount());
    LOG.info("Exported positions for all partitions: {}", exportedPositions);

    // Load backup metadata for each partition in parallel
    final var metadataByPartition = loadMetadataForAllPartitions(exportedPositions.size());

    final var restorableBackups =
        RestorePointResolver.resolve(metadataByPartition, from, to, exportedPositions);
    verifyLastBackupsHoldThePartitions(restorableBackups, exportedPositions.size());

    final var partitions = restorableBackups.partitions();
    LOG.info(
        "Restoring RDBMS backups in range [{},{}] to global checkpoint {}: {}",
        from,
        to,
        restorableBackups.globalCheckpointId(),
        partitions);
    return partitions;
  }

  private Map<Integer, PartitionRestore> resolveTimeRangeBackups(
      final Instant from, @Nullable final Instant to) {
    final var partitionCount = configuration.getCluster().getPartitionsCount();

    // Load backup metadata for each partition in parallel
    final var metadataByPartition = loadMetadataForAllPartitions(partitionCount);

    final var restorableBackups = RestorePointResolver.resolve(metadataByPartition, from, to, null);

    final var partitions = restorableBackups.partitions();
    LOG.info(
        "Restoring time-range backups in range [{},{}] to global checkpoint {}: {}",
        from,
        to,
        restorableBackups.globalCheckpointId(),
        partitions);
    return partitions;
  }

  /**
   * The partitions to restore are those of the last backups, which have to be the ones the RDBMS
   * holds exported positions for.
   */
  private void verifyLastBackupsHoldThePartitions(
      final RestorableBackups restorableBackups, final int exportedPartitionCount) {
    restorableBackups.partitions().values().stream()
        .map(restore -> restore.backupIds().last())
        .distinct()
        .sorted()
        .forEach(
            lastBackup -> {
              final var backupPartitionCount = backupPartitionCount(lastBackup);
              if (backupPartitionCount != exportedPartitionCount) {
                throw new InvalidState(
                    Reason.BACKUPS_INCONSISTENT,
                    ("Cannot restore: backup %d was taken with %d partitions, but the RDBMS holds "
                            + "exported positions for %d")
                        .formatted(lastBackup, backupPartitionCount, exportedPartitionCount));
              }
            });
  }

  /**
   * The partition count recorded in the descriptor of the given backup, on any partition since
   * every partition's backup records the same count, rejected if more partitions are configured.
   */
  private int backupPartitionCount(final long backupId) {
    final var backupPartitionCount =
        joinStoreCall(
            backupStore
                .list(
                    new BackupIdentifierWildcardImpl(
                        Optional.empty(), Optional.empty(), CheckpointPattern.of(backupId)))
                .thenApply(
                    statuses ->
                        statuses.stream()
                            .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
                            .findAny()
                            .flatMap(BackupStatus::descriptor)
                            .orElseThrow(() -> new BackupNotFoundException(backupId))
                            .numberOfPartitions()));
    final var configuredPartitionCount = configuration.getCluster().getPartitionsCount();
    if (backupPartitionCount > configuredPartitionCount) {
      throw new InvalidArgument(
          "Cannot restore backup %d: it has %d partitions, but only %d are configured"
              .formatted(backupId, backupPartitionCount, configuredPartitionCount));
    }
    return backupPartitionCount;
  }

  /**
   * Restores partitions, where each partition may restore from different backups.
   *
   * <p>This is useful when partitions have different safe start checkpoints based on their exported
   * positions, but all need to reach the same global checkpoint. Only the given partitions are
   * restored, placed on the brokers as a cluster with that many partitions would place them.
   *
   * @param partitions what each partition is restored from, by partition id
   * @param validateConfig whether to validate the backup configuration
   * @param ignoreFilesInTarget files to ignore when checking if the data directory is empty
   */
  public void restore(
      final Map<Integer, PartitionRestore> partitions,
      final boolean validateConfig,
      final List<String> ignoreFilesInTarget)
      throws IOException, ExecutionException, InterruptedException {
    final var dataDirectory = Path.of(configuration.getData().getDirectory());

    verifyDataFolderIsEmpty(dataDirectory, ignoreFilesInTarget);

    final var partitionCount = partitions.size();
    final var backups = findBackups(partitions, validator(validateConfig, partitionCount));
    try {
      final var partitionsToRestore = collectPartitions(partitionCount);
      final var tasks = new ArrayList<Callable<Void>>(partitionsToRestore.size());
      for (final var partition : partitionsToRestore) {
        final var partitionId = partition.partition().id().id();
        final var restore = partitions.get(partitionId);
        final var partitionBackups = backups.get(partitionId);
        tasks.add(
            () -> {
              restorePartition(partition, restore, partitionBackups);
              return null;
            });
      }
      for (final var result : executor.invokeAll(tasks)) {
        result.get(); // throw exception if any of the tasks failed
      }

      if (configuration.getCluster().getNodeId() == 0) {
        restoreTopologyFile(partitionCount);
      }
    } catch (final ExecutionException | InterruptedException e) {
      LOG.error("Failed to restore broker. Deleting data directory {}", dataDirectory, e);
      FileUtil.deleteFolderContents(dataDirectory);
      throw e;
    }
  }

  private void restoreTopologyFile(final int partitionCount)
      throws ExecutionException, InterruptedException, IOException {
    final var coordinatorId = MemberId.from("0");
    LOG.info("Restoring topology file");
    final var file =
        Path.of(configuration.getData().getDirectory())
            .resolve(ClusterConfigurationManagerService.TOPOLOGY_FILE_NAME);
    final var staticConfiguration =
        StaticConfigurationGenerator.getStaticConfiguration(
            configuration, partitionCount, coordinatorId);
    final var initializer = new StaticInitializer(staticConfiguration);
    // it's ok to block, it's not really async
    final var base = initializer.initialize().get();
    final var configuration =
        new ClusterConfiguration(
            base.version(),
            base.members(),
            base.lastChange(),
            Optional.of(
                ClusterChangePlan.initForRestore(
                    List.of(new UpdateRoutingState(coordinatorId, Optional.empty())))),
            base.routingState(),
            base.clusterId(),
            base.incarnationNumber());
    final var persistedConfiguration =
        PersistedClusterConfiguration.ofFile(file, new ProtoBufSerializer());
    persistedConfiguration.update(configuration);
    LOG.info("Successfully restored topology file {}", base);
  }

  /**
   * Finds the backups of every local partition before any partition writes to the data directory.
   * The partitions are restored in parallel, so finding each partition's backups as it is restored
   * would let a missing backup fail one partition after another one had written its data, while the
   * restore app reports a failure with a reason as having left the data directory untouched.
   * Creating the partitions writes their directories, so this works from the partition ids.
   */
  private Map<Integer, SortedMap<Long, BackupIdentifier>> findBackups(
      final Map<Integer, PartitionRestore> partitions, final BackupValidator validator) {
    final var lookups =
        new HashMap<Integer, CompletableFuture<SortedMap<Long, BackupIdentifier>>>();
    for (final var metadata : localPartitions(partitions.size())) {
      final var partitionId = metadata.id().id();
      final var restore = partitions.get(partitionId);
      if (restore == null) {
        throw new IllegalArgumentException("No backup IDs provided for partition " + partitionId);
      }
      lookups.put(
          partitionId,
          CompletableFuture.supplyAsync(
              () ->
                  PartitionRestoreService.findBackups(
                      backupStore, partitionId, restore.backupIds(), validator),
              executor));
    }
    final var backups = new HashMap<Integer, SortedMap<Long, BackupIdentifier>>();
    for (final var lookup : lookups.entrySet()) {
      try {
        backups.put(lookup.getKey(), lookup.getValue().join());
      } catch (final CompletionException e) {
        throw e.getCause() instanceof final RuntimeException cause ? cause : e;
      }
    }
    return backups;
  }

  private BackupValidator validator(final boolean validateConfig, final int partitionCount) {
    if (validateConfig) {
      return new ValidatePartitionCount(partitionCount);
    }
    LOG.warn("Restoring without validating backup");
    return BackupValidator.none();
  }

  private void restorePartition(
      final InstrumentedRaftPartition partition,
      final PartitionRestore restore,
      final SortedMap<Long, BackupIdentifier> backups)
      throws IOException, FlushException {
    final RaftPartition raftPartition = partition.partition();
    final var registry = partition.registry();
    final var restoreService =
        new PartitionRestoreService(
            backupStore,
            partition.partition(),
            configuration.getCluster().getNodeId(),
            new ChecksumProviderRocksDBImpl(),
            partition.registry(),
            // The restore recreates the topology file from the static configuration, and the
            // partitions come from the same configuration. Thus Raft can use the restored members.
            RaftMembersSource.TARGET_TOPOLOGY);
    try {
      restoreService.restore(restore, backups);
      LOG.info("Successfully restored partition {} from {}.", raftPartition.id().id(), restore);
    } finally {
      MicrometerUtil.close(registry);
    }
  }

  /** The local partitions of a cluster with {@code partitionCount} partitions. */
  private Set<InstrumentedRaftPartition> collectPartitions(final int partitionCount) {
    final var raftPartitionFactory = new RaftPartitionFactory(configuration);
    return localPartitions(partitionCount).stream()
        .map(metadata -> createRaftPartition(metadata, raftPartitionFactory))
        .collect(Collectors.toSet());
  }

  private List<PartitionMetadata> localPartitions(final int partitionCount) {
    final var localBrokerId = configuration.getCluster().getNodeId();
    final var localMember = MemberId.from(String.valueOf(localBrokerId));
    final var clusterTopology =
        new PartitionDistribution(
            StaticConfigurationGenerator.getStaticConfiguration(
                    configuration, partitionCount, localMember)
                .generatePartitionDistribution());
    return clusterTopology.partitions().stream()
        .filter(partitionMetadata -> partitionMetadata.members().contains(localMember))
        .toList();
  }

  private InstrumentedRaftPartition createRaftPartition(
      final PartitionMetadata metadata, final RaftPartitionFactory factory) {
    final var partitionId = metadata.id().id();
    final var partitionRegistry =
        MicrometerUtil.wrap(meterRegistry, PartitionKeyNames.tags(partitionId));

    return new InstrumentedRaftPartition(
        factory.createRaftPartition(metadata, partitionRegistry), partitionRegistry);
  }

  private void verifyDataFolderIsEmpty(
      final Path dataDirectory, final List<String> ignoreFilesInTarget) throws IOException {
    if (!dataFolderIsEmpty(dataDirectory, ignoreFilesInTarget)) {
      LOG.error(
          "Brokers's data directory {} is not empty. Aborting restore to avoid overwriting data. Please restart with a clean directory.",
          dataDirectory);
      throw new DirectoryNotEmptyException(dataDirectory.toString());
    }
  }

  private boolean dataFolderIsEmpty(final Path dir, final List<String> ignoreFilesInTarget)
      throws IOException {
    if (!Files.exists(dir)) {
      return true;
    }

    try (final var entries = Files.list(dir)) {
      return entries
          // ignore configured files/directories that we don't care about, e.g. `lost+found`.
          .filter(path -> ignoreFilesInTarget.stream().noneMatch(path::endsWith))
          .findFirst()
          .isEmpty();
    }
  }

  /**
   * The exported positions of the partitions the RDBMS holds: partitions 1 up to the first one
   * without an exported position. Partitions without one after that are fine, e.g. those a scale-up
   * added after the database was restored, but a position after a missing one means the database is
   * inconsistent.
   */
  private Map<Integer, Long> exportedPositions(final int partitionCount) {
    final var positionByPartition =
        FuturesUtil.parTraverse(
                IntStream.rangeClosed(1, partitionCount).boxed().toList(),
                partition ->
                    CompletableFuture.supplyAsync(
                        () -> {
                          final var positionModel = exporterPositionMapper.findOne(partition);
                          return Map.entry(
                              partition,
                              Optional.ofNullable(positionModel)
                                  .map(ExporterPositionModel::lastExportedPosition));
                        },
                        executor))
            .join()
            .stream()
            .collect(Collectors.toMap(Entry::getKey, Entry::getValue, (a, b) -> a, TreeMap::new));

    final var positions = new TreeMap<Integer, Long>();
    var firstMissing = 0;
    for (final var entry : positionByPartition.entrySet()) {
      final var partition = entry.getKey();
      if (entry.getValue().isEmpty()) {
        if (firstMissing == 0) {
          firstMissing = partition;
        }
      } else if (firstMissing != 0) {
        throw new InvalidState(
            Reason.INVALID_REQUEST,
            "The RDBMS holds an exported position for partition %d but none for partition %d"
                .formatted(partition, firstMissing));
      } else {
        positions.put(partition, entry.getValue().get());
      }
    }
    if (positions.isEmpty()) {
      throw new InvalidArgument("No exported position found for partition 1 in RDBMS");
    }
    return positions;
  }

  private List<BackupMetadata> loadMetadataForAllPartitions(final int partitionCount) {
    return joinStoreCall(
        FuturesUtil.parTraverse(
            IntStream.rangeClosed(1, partitionCount).boxed().toList(),
            partition ->
                backupStore
                    .loadBackupMetadata(partition)
                    .thenApply(bytes -> bytes.flatMap(content -> parseMetadata(partition, content)))
                    .thenApply(
                        opt ->
                            opt.orElseThrow(
                                () ->
                                    new InvalidState(
                                        Reason.BACKUPS_INCONSISTENT,
                                        "No backup metadata found for partition " + partition)))));
  }

  /**
   * Metadata that cannot be parsed is reported as missing. This does not go through {@link
   * BackupMetadataSyncer#load}, which reports a failed store the same way: a store that is
   * unavailable must fail as such, as retrying may help.
   */
  private static Optional<BackupMetadata> parseMetadata(
      final int partitionId, final byte[] content) {
    try {
      return Optional.of(BackupMetadataSyncer.MAPPER.readValue(content, BackupMetadata.class));
    } catch (final IOException e) {
      LOG.warn("Failed to parse backup metadata for partition {}", partitionId, e);
      return Optional.empty();
    }
  }

  /** Waits for a call to the backup store, naming the reason if the store failed. */
  private static <T> T joinStoreCall(final CompletableFuture<T> call) {
    try {
      return call.join();
    } catch (final CompletionException e) {
      throw BackupStoreFailure.of(e);
    }
  }

  @Override
  public void close() {
    try {
      backupStore.closeAsync().join();
      executor.shutdown();
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (final InterruptedException e) {
      // Not much we can do here, just report in case it's a bug in the shutdown process.
      LOG.warn("Interrupted while waiting for executor to shutdown", e);
      Thread.currentThread().interrupt();
    }
  }

  static final class ValidatePartitionCount implements BackupValidator {
    private final int expectedPartitionCount;

    ValidatePartitionCount(final int expectedPartitionCount) {
      this.expectedPartitionCount = expectedPartitionCount;
    }

    @Override
    public BackupStatus validateStatus(final BackupStatus status) throws BackupNotValidException {
      final var descriptor =
          status
              .descriptor()
              .orElseThrow(
                  () -> new BackupNotValidException(status, "Backup does not have a descriptor"));
      if (descriptor.numberOfPartitions() != expectedPartitionCount) {
        throw new BackupNotValidException(
            status,
            "Expected backup to have %d partitions, but has %d"
                .formatted(expectedPartitionCount, descriptor.numberOfPartitions()));
      }
      return status;
    }
  }

  private record InstrumentedRaftPartition(
      RaftPartition partition, CompositeMeterRegistry registry) {}
}
