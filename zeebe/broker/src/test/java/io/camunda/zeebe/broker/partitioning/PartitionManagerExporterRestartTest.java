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

import io.camunda.zeebe.broker.exporter.repo.ExporterLoadException;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.system.partitions.impl.steps.TenantBackupStore;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

final class PartitionManagerExporterRestartTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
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
    return PartitionManagerBackupCleanupTest.createManager(
        new TenantBackupStore(cfg -> null),
        TIMEOUT,
        PhysicalTenantActorSchedulers.shared(mock(ActorScheduler.class)),
        exporterRepository);
  }
}
