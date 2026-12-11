/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServices;
import io.camunda.zeebe.broker.exporter.repo.ExporterLoadException;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.system.partitions.impl.steps.TenantBackupStore;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.FeatureFlags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

final class PartitionManagerExporterRestartTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final String TENANT_ID = "tenant-1";
  private static final Map<String, Object> ARGS = Map.of("password", "new");

  private final ExporterRepository exporterRepository = mock(ExporterRepository.class);
  private final PartitionManagerImpl manager = createManager(exporterRepository);
  private int partitions;

  @Test
  void shouldRestartTheExporterOnEveryPartitionWithItsNewArguments() throws Exception {
    // given
    final var first = new TestActorFuture<Void>();
    final var second = new TestActorFuture<Void>();
    final var firstPartition = partitionRestarting(first);
    final var secondPartition = partitionRestarting(second);

    // when
    final var restarted = manager.restartExporter("exporter", ARGS);
    first.complete(null);
    second.complete(null);

    // then
    assertThat(restarted).succeedsWithin(TIMEOUT);
    verify(exporterRepository).replaceArguments("exporter", ARGS);
    verify(firstPartition).restartExporter("exporter");
    verify(secondPartition).restartExporter("exporter");
  }

  @Test
  void shouldNotCompleteBeforeEveryPartitionRestartedTheExporter() {
    // given
    final var first = new TestActorFuture<Void>();
    partitionRestarting(first);
    partitionRestarting(new TestActorFuture<>());

    // when
    final var restarted = manager.restartExporter("exporter", ARGS);
    first.complete(null);

    // then
    assertThat(restarted.isDone()).isFalse();
  }

  @Test
  void shouldCompleteOnceTheArgumentsAreReplacedEvenIfAPartitionFailsToRestartTheExporter() {
    // given
    final var first = new TestActorFuture<Void>();
    final var second = new TestActorFuture<Void>();
    partitionRestarting(first);
    partitionRestarting(second);

    // when
    final var restarted = manager.restartExporter("exporter", ARGS);
    first.completeExceptionally(new IllegalStateException("partition is closing"));
    second.complete(null);

    // then
    assertThat(restarted).succeedsWithin(TIMEOUT);
  }

  @Test
  void shouldNotRestartTheExporterWhenItRejectsTheNewArguments() throws Exception {
    // given
    final var partition = partitionRestarting(new TestActorFuture<>());
    final var rejected = new ExporterLoadException("exporter", "rejected the arguments");
    when(exporterRepository.replaceArguments("exporter", ARGS)).thenThrow(rejected);

    // when
    final var restarted = manager.restartExporter("exporter", ARGS);

    // then
    assertThat(restarted)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCause(rejected);
    verify(partition, never()).restartExporter(any());
  }

  private ZeebePartition partitionRestarting(final ActorFuture<Void> restart) {
    final var zeebePartition = mock(ZeebePartition.class);
    when(zeebePartition.restartExporter("exporter")).thenReturn(restart);
    final var partition = mock(Partition.class);
    when(partition.zeebePartition()).thenReturn(zeebePartition);
    manager.registerPartitionForTesting(++partitions, partition);
    return zeebePartition;
  }

  private static PartitionManagerImpl createManager(final ExporterRepository exporterRepository) {
    final var clusterServices = mock(ClusterServices.class);
    when(clusterServices.getMembershipService()).thenReturn(mock(ClusterMembershipService.class));
    final var brokerCfg = new BrokerCfg();

    return new PartitionManagerImpl(
        TENANT_ID,
        new TestConcurrencyControl(),
        PhysicalTenantActorSchedulers.shared(mock(ActorScheduler.class)),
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
        new TenantBackupStore(cfg -> null),
        BackupCompressionBudget.withConcurrency(1),
        TIMEOUT,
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
