/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServices;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.broker.partitioning.startup.PartitionStartupContext;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.partitions.impl.steps.TenantBackupStore;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.FeatureFlags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class PartitionManagerBackupCleanupTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final String TENANT_ID = "tenant-1";

  @Test
  void shouldCloseBackupResourcesOnlyAfterAllPartitionsStop() throws IOException {
    // given
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore = new TenantBackupStore(cfg -> store);
    tenantStore.acquire(new BackupCfg()).join();
    final var manager = createManager(tenantStore, Duration.ofSeconds(5));
    final var p1Stop = new CompletableActorFuture<Partition>();
    final var p2Stop = new CompletableActorFuture<Partition>();
    final var p1 = mockStoppingPartition(p1Stop);
    final var p2 = mockStoppingPartition(p2Stop);
    manager.registerPartitionForTesting(1, p1);
    manager.registerPartitionForTesting(2, p2);

    // when - stop starts and only p1 finishes
    final var stopped = manager.stop();
    p1Stop.complete(p1);

    // then - resources remain open while p2 is still stopping
    verify(store, never()).closeAsync();
    assertThat(manager.backupCompressor().compress(() -> "open")).isEqualTo("open");
    assertThat(stopped.isDone()).isFalse();

    // when - final partition completes stopping
    p2Stop.complete(p2);

    // then - shared store and backup compressor close cleanly
    assertThat(stopped).succeedsWithin(TIMEOUT);
    verify(store, times(1)).closeAsync();
    assertCompressorClosed(manager);
  }

  @Test
  void shouldCloseBackupResourcesPreservingOriginalErrorWhenPartitionStopFails() {
    // given
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var tenantStore = new TenantBackupStore(cfg -> store);
    tenantStore.acquire(new BackupCfg()).join();
    final var manager = createManager(tenantStore, Duration.ofSeconds(5));
    final var failure = new IllegalStateException("partition-stop-boom");
    final var p1Stop = new CompletableActorFuture<Partition>();
    p1Stop.completeExceptionally(failure);
    manager.registerPartitionForTesting(1, mockStoppingPartition(p1Stop));

    // when
    final var stopped = manager.stop();

    // then
    assertThat(stopped)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .satisfies(e -> assertThat(e.getCause().getSuppressed()).containsExactly(failure));
    verify(store, times(1)).closeAsync();
    assertCompressorClosed(manager);
  }

  @Test
  void shouldBoundStalledBackupStoreClosePreservingPartitionStopError() {
    // given - hung closeAsync() that never completes
    final var store = mock(BackupStore.class);
    when(store.closeAsync()).thenReturn(new CompletableFuture<>());
    final var tenantStore = new TenantBackupStore(cfg -> store);
    tenantStore.acquire(new BackupCfg()).join();
    final var manager = createManager(tenantStore, Duration.ofMillis(80));
    final var failure = new IllegalStateException("original-partition-error");
    final var p1Stop = new CompletableActorFuture<Partition>();
    p1Stop.completeExceptionally(failure);
    manager.registerPartitionForTesting(1, mockStoppingPartition(p1Stop));

    // when
    final var stopped = manager.stop();

    // then
    assertThat(stopped)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .satisfies(e -> assertThat(e.getCause().getSuppressed()).containsExactly(failure));
    verify(store, times(1)).closeAsync();
    assertCompressorClosed(manager);
  }

  @Test
  void shouldRunBackupCompressionInThreadGroupOfTenantPoolCreatedAfterManager() throws IOException {
    // given - the tenant's dedicated pool only exists once its first actor is submitted
    final var tenantScheduler = mock(ActorScheduler.class);
    when(tenantScheduler.stop()).thenReturn(CompletableFuture.completedFuture(null));
    final var schedulers =
        PhysicalTenantActorSchedulers.dedicated(
            id ->
                new TenantScheduler(tenantScheduler, new ThreadGroup("physical-tenant-" + id), 2));
    final var manager =
        createManager(new TenantBackupStore(cfg -> null), Duration.ofSeconds(5), schedulers);
    assertThat(schedulers.threadGroupOf(TENANT_ID)).isEmpty();

    try {
      // when
      schedulers.schedulingService(TENANT_ID).submitActor(mock(Actor.class));
      final var workerGroup =
          manager.backupCompressor().compress(() -> Thread.currentThread().getThreadGroup());
      final var workerName =
          manager.backupCompressor().compress(() -> Thread.currentThread().getName());

      // then
      assertThat(workerGroup).isSameAs(schedulers.threadGroupOf(TENANT_ID).orElseThrow());
      assertThat(workerName).startsWith("backup-compressor-" + TENANT_ID + "-");
    } finally {
      assertThat(manager.stop()).succeedsWithin(TIMEOUT);
      schedulers.close();
    }
  }

  @Test
  void shouldReleaseSharedBackupStoreWhenLastPartitionLeaves() {
    // given
    final var firstStore = mock(BackupStore.class);
    final var secondStore = mock(BackupStore.class);
    when(firstStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    when(secondStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var created = new AtomicInteger();
    final var tenantStore =
        new TenantBackupStore(cfg -> created.incrementAndGet() == 1 ? firstStore : secondStore);
    assertThat(tenantStore.acquire(new BackupCfg()).join()).isSameAs(firstStore);
    final var manager = createManager(tenantStore, Duration.ofSeconds(5));
    manager.registerPartitionForTesting(1, mockLeavingPartition());
    manager.registerPartitionForTesting(2, mockLeavingPartition());
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger(PartitionManagerImpl.class);
    recorder.start();
    logger.addAppender(recorder);

    // when - partition 1 leaves (sibling partition 2 still registered)
    assertThat(manager.leave(1)).succeedsWithin(TIMEOUT);

    // then - shared store stays open
    verify(firstStore, never()).closeAsync();

    // when - last partition leaves
    assertThat(manager.leave(2)).succeedsWithin(TIMEOUT);

    // then - shared store closes without warnings and a subsequent acquire creates a fresh store
    logger.removeAppender(recorder);
    recorder.stop();
    assertThat(recorder.getAppendedEvents()).noneMatch(event -> event.getLevel() == Level.WARN);
    verify(firstStore, times(1)).closeAsync();
    assertThat(tenantStore.acquire(new BackupCfg()).join()).isSameAs(secondStore);
    assertThat(created.get()).isEqualTo(2);
    assertThat(manager.stop()).succeedsWithin(TIMEOUT);
    verify(secondStore, times(1)).closeAsync();
    assertCompressorClosed(manager);
  }

  @Test
  void shouldCompleteLeaveWhenReleasingSharedBackupStoreFails() {
    // given
    final var store = mock(BackupStore.class);
    when(store.closeAsync())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("close-boom")));
    final var tenantStore = new TenantBackupStore(cfg -> store);
    assertThat(tenantStore.acquire(new BackupCfg()).join()).isSameAs(store);
    final var manager = createManager(tenantStore, Duration.ofSeconds(5));
    manager.registerPartitionForTesting(1, mockLeavingPartition());
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger(PartitionManagerImpl.class);
    recorder.start();
    logger.addAppender(recorder);

    try {
      // when - last partition leaves while releasing the shared store fails
      final var left = manager.leave(1);

      // then - leave still completes and the release failure is only logged
      assertThat(left).succeedsWithin(TIMEOUT);
      verify(store, times(1)).closeAsync();
      assertThat(recorder.getAppendedEvents())
          .anySatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getMessage().getFormattedMessage())
                    .contains("Failed to release shared backup store")
                    .contains("tenant-1");
                assertThat(event.getThrown()).hasMessageContaining("close-boom");
              });
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
    assertThat(manager.stop()).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldDeletePartitionDataOnLeaveOnlyAfterItsInFlightSavesFinished(
      @TempDir final Path partitionDirectory) {
    // given - partitions 1 and 2 each have a save in flight, and partition 1 already stepped down
    final var shared = mock(BackupStore.class);
    final var partition1Backup = mock(Backup.class);
    final var partition2Backup = mock(Backup.class);
    final var partition1Save = new CompletableFuture<Void>();
    when(shared.save(partition1Backup)).thenReturn(partition1Save);
    when(shared.save(partition2Backup)).thenReturn(new CompletableFuture<>());
    final var tenantStore = new TenantBackupStore(cfg -> shared);
    final var store = tenantStore.acquire(new BackupCfg()).join();
    final var partition1Handle = tenantStore.openPartitionHandle(1, store);
    partition1Handle.save(partition1Backup);
    tenantStore.openPartitionHandle(2, store).save(partition2Backup);
    assertThat(partition1Handle.closeAsync()).isCompleted();
    final var manager = createManager(tenantStore, Duration.ofSeconds(5));
    manager.registerPartitionForTesting(1, leavingPartition(1, partitionDirectory));
    manager.registerPartitionForTesting(2, mockLeavingPartition());

    // when
    final var left = manager.leave(1);

    // then - the partition's files stay while its save still reads them
    assertThat(left.isDone()).isFalse();
    assertThat(partitionDirectory).exists();

    // when
    partition1Save.complete(null);

    // then - partition 2's save does not delay the leave
    assertThat(left).succeedsWithin(TIMEOUT);
    assertThat(partitionDirectory).doesNotExist();
  }

  private static Partition leavingPartition(final int partitionId, final Path partitionDirectory) {
    final var raftPartition = mock(RaftPartition.class);
    when(raftPartition.leave()).thenReturn(CompletableFuture.completedFuture(raftPartition));
    final var metadata = mock(PartitionMetadata.class);
    when(metadata.id()).thenReturn(new PartitionId(TENANT_ID, partitionId));
    final var context = mock(PartitionStartupContext.class);
    when(context.partitionId()).thenReturn(partitionId);
    when(context.partitionMetadata()).thenReturn(metadata);
    when(context.concurrencyControl()).thenReturn(new TestConcurrencyControl());
    when(context.raftPartition()).thenReturn(raftPartition);
    when(context.partitionDirectory()).thenReturn(partitionDirectory);
    return Partition.bootstrapping(context);
  }

  private static Partition mockStoppingPartition(
      final CompletableActorFuture<Partition> stopFuture) {
    final var partition = mock(Partition.class);
    when(partition.stop()).thenReturn(stopFuture);
    return partition;
  }

  private static Partition mockLeavingPartition() {
    final var partition = mock(Partition.class);
    when(partition.leave(any())).thenReturn(CompletableActorFuture.completed(null));
    return partition;
  }

  private static void assertCompressorClosed(final PartitionManagerImpl manager) {
    assertThatThrownBy(() -> manager.backupCompressor().compress(() -> "closed"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("closed");
  }

  private static PartitionManagerImpl createManager(
      final TenantBackupStore tenantBackupStore, final Duration backupCleanupTimeout) {
    return createManager(
        tenantBackupStore,
        backupCleanupTimeout,
        PhysicalTenantActorSchedulers.shared(mock(ActorScheduler.class)));
  }

  private static PartitionManagerImpl createManager(
      final TenantBackupStore tenantBackupStore,
      final Duration backupCleanupTimeout,
      final PhysicalTenantActorSchedulers schedulers) {
    return createManager(
        tenantBackupStore, backupCleanupTimeout, schedulers, mock(ExporterRepository.class));
  }

  static PartitionManagerImpl createManager(
      final TenantBackupStore tenantBackupStore,
      final Duration backupCleanupTimeout,
      final PhysicalTenantActorSchedulers schedulers,
      final ExporterRepository exporterRepository) {
    final var clusterServices = mock(ClusterServices.class);
    when(clusterServices.getMembershipService()).thenReturn(mock(ClusterMembershipService.class));
    final var brokerCfg = new BrokerCfg();

    return new PartitionManagerImpl(
        TENANT_ID,
        new TestConcurrencyControl(),
        schedulers,
        brokerCfg,
        mock(BrokerInfo.class),
        clusterServices,
        mock(BrokerHealthCheckService.class),
        mock(DiskSpaceUsageMonitor.class),
        List.of(),
        List.of(),
        exporterRepository,
        mock(AtomixServerTransport.class),
        mock(JobStreamer.class),
        mock(ClusterConfigurationService.class),
        new SimpleMeterRegistry(),
        OpenTelemetry.noop(),
        mock(BrokerClient.class),
        null,
        tenantBackupStore,
        BackupCompressionBudget.withConcurrency(1),
        BackupReadRateLimiter.unlimited(),
        backupCleanupTimeout,
        mock(EngineSecurityConfig.class),
        null,
        mock(BrokerRequestAuthorizationConverter.class),
        FeatureFlags.createDefault(),
        mock(SecretStoreRegistry.class),
        mock(ClusterBehaviorTracker.class),
        mock(EngineFactory.class),
        mock(FanoutFactory.class),
        mock(TopologyManagerImpl.class));
  }
}
