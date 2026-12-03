/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.dynamic.config.api.RestoreStatus.PartitionRestoreState;
import io.camunda.zeebe.dynamic.config.state.ClusterChangePlan.Status;
import io.camunda.zeebe.dynamic.config.state.CompletedChange;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DependencyChangePlan;
<<<<<<< HEAD:zeebe/dynamic-config/src/test/java/io/camunda/zeebe/dynamic/config/api/RestoreStatusTest.java
=======
import io.camunda.zeebe.dynamic.config.state.DependencyChangePlan.Status;
import io.camunda.zeebe.dynamic.config.state.GlobalConfiguration;
>>>>>>> 0df590db (fix: report the restore's cluster change id in the restore status):zeebe/dynamic-config/api/src/test/java/io/camunda/zeebe/dynamic/config/api/RestoreStatusTest.java
import io.camunda.zeebe.dynamic.config.state.Mode;
import io.camunda.zeebe.dynamic.config.state.OperationGraph;
import io.camunda.zeebe.dynamic.config.state.OperationId;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.AwaitModeChangeOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.ModeChangeOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.PartitionChangeOperation.PartitionJoinOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.PartitionChangeOperation.PartitionPreRestoreOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.PartitionChangeOperation.PartitionRestoreOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.UpdateIncarnationNumberOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.dynamic.config.state.PhasedChangePlan;
import io.camunda.zeebe.dynamic.config.state.PhasedChangePlan.PartitionGroupPhase;
import io.camunda.zeebe.dynamic.config.state.PhasedChangeState;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

final class RestoreStatusTest {

  // The group plan's id is derived from the group's version; it must never be reported as the
  // restore's change id, so it differs from CLUSTER_CHANGE_ID on purpose.
  private static final long GROUP_PLAN_ID = 42L;
  private static final long CLUSTER_CHANGE_ID = 7L;
  private static final String GROUP = CurrentClusterConfiguration.DEFAULT_GROUP;
  private static final String OTHER_GROUP = "other";
  private static final MemberId BROKER_1 = MemberId.from("1");
  private static final MemberId BROKER_2 = MemberId.from("2");
  private static final Instant STARTED_AT = Instant.parse("2024-01-01T10:00:00Z");

  @Test
  void shouldReturnEmptyWhenNoChange() {
    // given
    final var configuration = PartitionGroupConfiguration.empty(1);

    // when / then
    assertThat(statusOf(configuration)).isEmpty();
  }

  @Test
  void shouldReturnEmptyWhenOnlyLastChangeIsPresent() {
    // given
    // even if the last completed change happens to carry the restore sentinel id, there is no
    // pending change plan, so no restore can be in progress.
    final var lastChange =
        new CompletedChange(
            GROUP_PLAN_ID, Status.COMPLETED, STARTED_AT, STARTED_AT.plusSeconds(60));
    final var configuration =
        new PartitionGroupConfiguration(
            0, 0, Map.of(), Optional.empty(), Optional.empty(), Optional.of(lastChange));

    // when / then
    assertThat(statusOf(configuration)).isEmpty();
  }

  @Test
  void shouldReturnEmptyForUnrelatedPendingChange() {
    // given
    // an ordinary partition join, not part of a restore, must not be misdetected.
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(new PartitionJoinOperation(BROKER_1, 1, 1, true))));

    // when / then
    assertThat(statusOf(configuration)).isEmpty();
  }

  @Test
  void shouldReturnEmptyForPendingModeTransitionWithoutRestoreOps() {
    // given
    // a plain mode transition to PROCESSING that never involved a restore operation.
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(new ModeChangeOperation(BROKER_1, Mode.PROCESSING))));

    // when / then
    assertThat(statusOf(configuration)).isEmpty();
  }

  @Test
  void shouldMapInProgressRestoreWithPerPartitionDetail() {
    // given
    // broker 1: partition 1 fully restored, partition 2 pre-restored but restore still pending
    final var configuration =
        new PartitionGroupConfiguration(
            0,
            PartitionGroupConfiguration.INITIAL_INCARNATION_NUMBER,
            Map.of(),
            Optional.empty(),
            Optional.of(
                new DependencyChangePlan(
                    GROUP_PLAN_ID,
                    Status.IN_PROGRESS,
                    STARTED_AT,
                    OperationGraph.sequential(
                        List.of(
                            new PartitionPreRestoreOperation(BROKER_1, 1),
                            new PartitionRestoreOperation(BROKER_1, 1, backups(10L, 11L)),
                            new PartitionPreRestoreOperation(BROKER_1, 2),
                            new PartitionRestoreOperation(BROKER_1, 2, backups(20L)),
                            new ModeChangeOperation(BROKER_1, Mode.PROCESSING))),
                    new TreeMap<>(
                        Map.of(
                            new OperationId(0),
                            STARTED_AT.plusSeconds(1),
                            new OperationId(1),
                            STARTED_AT.plusSeconds(2),
                            new OperationId(2),
                            STARTED_AT.plusSeconds(3))))),
            Optional.empty());

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    assertThat(status.status()).isEqualTo(Status.IN_PROGRESS);
    assertThat(status.changeId()).isEqualTo(CLUSTER_CHANGE_ID);
    assertThat(status.startedAt()).isEqualTo(STARTED_AT);
    assertThat(status.brokers()).hasSize(1);

    final var broker = status.brokers().getFirst();
    assertThat(broker.brokerId()).isEqualTo("1");
    assertThat(broker.partitionsRestored()).isEqualTo(1);
    assertThat(broker.partitionsToRestore()).isEqualTo(2);
    assertThat(broker.partitions()).hasSize(2);

    final var partition1 = broker.partitions().get(0);
    assertThat(partition1.partitionId()).isEqualTo(1);
    assertThat(partition1.state()).isEqualTo(PartitionRestoreState.RESTORED);
    assertThat(partition1.backupIds()).containsExactly(10L, 11L);
    assertThat(partition1.completedAt()).isEqualTo(STARTED_AT.plusSeconds(2));

    final var partition2 = broker.partitions().get(1);
    assertThat(partition2.partitionId()).isEqualTo(2);
    assertThat(partition2.state()).isEqualTo(PartitionRestoreState.RESTORING);
    assertThat(partition2.backupIds()).containsExactly(20L);
    assertThat(partition2.completedAt()).isNull();
  }

  @Test
  void shouldMarkPartitionPendingWhenPreRestoreNotDone() {
    // given
    final var pre1 = new PartitionPreRestoreOperation(BROKER_1, 1);
    final var restore1 = new PartitionRestoreOperation(BROKER_1, 1, backups(10L));
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(OperationGraph.sequential(List.of(pre1, restore1)));

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    final var partition = status.brokers().getFirst().partitions().getFirst();
    assertThat(partition.state()).isEqualTo(PartitionRestoreState.PENDING);
    assertThat(partition.completedAt()).isNull();
    assertThat(status.brokers().getFirst().partitionsRestored()).isZero();
  }

  @Test
  void shouldDetectInProgressRestoreWhileFinishingModeTransition() {
    // given
    // all restore operations completed; only the trailing mode-transition-to-PROCESSING remains
    // pending. This must still be reported as an in-progress restore.
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(
                        new PartitionPreRestoreOperation(BROKER_1, 1),
                        new PartitionRestoreOperation(BROKER_1, 1, backups(10L)),
                        new ModeChangeOperation(BROKER_1, Mode.PROCESSING),
                        new AwaitModeChangeOperation(BROKER_1, Mode.PROCESSING))))
            .completeOperation(new OperationId(0), UnaryOperator.identity())
            .completeOperation(new OperationId(1), UnaryOperator.identity());

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    assertThat(status.brokers()).hasSize(1);
    final var partition = status.brokers().getFirst().partitions().getFirst();
    assertThat(partition.state()).isEqualTo(PartitionRestoreState.RESTORED);
  }

  @Test
  void shouldDetectInProgressRestoreWhileFinishingIncarnationNumberUpdate() {
    // given
    // all restore and mode-transition operations completed; only the trailing
    // UpdateIncarnationNumberOperation remains pending. This must still be reported as an
    // in-progress restore.
    final var configuration =
        new PartitionGroupConfiguration(
                0, 0, Map.of(), Optional.empty(), Optional.empty(), Optional.empty())
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(
                        new PartitionPreRestoreOperation(BROKER_1, 1),
                        new PartitionRestoreOperation(BROKER_1, 1, backups(10L)),
                        new ModeChangeOperation(BROKER_1, Mode.PROCESSING),
                        new AwaitModeChangeOperation(BROKER_1, Mode.PROCESSING),
                        new UpdateIncarnationNumberOperation(BROKER_1))))
            .completeOperation(new OperationId(0), UnaryOperator.identity())
            .completeOperation(new OperationId(1), UnaryOperator.identity())
            .completeOperation(new OperationId(2), UnaryOperator.identity())
            .completeOperation(new OperationId(3), UnaryOperator.identity());

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    assertThat(status.brokers()).hasSize(1);
    final var partition = status.brokers().getFirst().partitions().getFirst();
    assertThat(partition.state()).isEqualTo(PartitionRestoreState.RESTORED);
  }

  @Test
  void shouldNotReportPartitionsMissingFromBackupWhileRestoring() {
    // given
    // the backup only contains partition 1, but the group has partitions 1 and 2: partition 2 is
    // wiped by its pre-restore and never restored. Broker 2 only holds the dropped partition 2.
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(
                        new PartitionPreRestoreOperation(BROKER_1, 1),
                        new PartitionPreRestoreOperation(BROKER_1, 2),
                        new PartitionPreRestoreOperation(BROKER_2, 2),
                        new PartitionRestoreOperation(BROKER_1, 1, backups(10L)),
                        new ModeChangeOperation(BROKER_1, Mode.PROCESSING))))
            .completeOperation(new OperationId(0), UnaryOperator.identity())
            .completeOperation(new OperationId(1), UnaryOperator.identity())
            .completeOperation(new OperationId(2), UnaryOperator.identity());

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    assertThat(status.brokers()).hasSize(1);
    final var broker = status.brokers().getFirst();
    assertThat(broker.brokerId()).isEqualTo("1");
    assertThat(broker.partitionsRestored()).isZero();
    assertThat(broker.partitionsToRestore()).isOne();
    assertThat(broker.partitions())
        .singleElement()
        .satisfies(
            partition -> {
              assertThat(partition.partitionId()).isEqualTo(1);
              assertThat(partition.state()).isEqualTo(PartitionRestoreState.RESTORING);
              assertThat(partition.backupIds()).containsExactly(10L);
            });
  }

  @Test
  void shouldNotReportPartitionsMissingFromBackupOnceRestored() {
    // given
    // same plan as above, but every partition in the backup has been restored, so the restore
    // must report all of its partitions as restored.
    final var configuration =
        PartitionGroupConfiguration.empty(0)
            .startGraphConfigurationChange(
                OperationGraph.sequential(
                    List.of(
                        new PartitionPreRestoreOperation(BROKER_1, 1),
                        new PartitionPreRestoreOperation(BROKER_1, 2),
                        new PartitionPreRestoreOperation(BROKER_2, 2),
                        new PartitionRestoreOperation(BROKER_1, 1, backups(10L)),
                        new ModeChangeOperation(BROKER_1, Mode.PROCESSING))))
            .completeOperation(new OperationId(0), UnaryOperator.identity())
            .completeOperation(new OperationId(1), UnaryOperator.identity())
            .completeOperation(new OperationId(2), UnaryOperator.identity())
            .completeOperation(new OperationId(3), UnaryOperator.identity());

    // when
    final var status = statusOf(configuration).orElseThrow();

    // then
    assertThat(status.brokers()).hasSize(1);
    final var broker = status.brokers().getFirst();
    assertThat(broker.brokerId()).isEqualTo("1");
    assertThat(broker.partitionsRestored()).isOne();
    assertThat(broker.partitionsToRestore()).isOne();
    assertThat(broker.partitions())
        .singleElement()
        .satisfies(
            partition -> {
              assertThat(partition.partitionId()).isEqualTo(1);
              assertThat(partition.state()).isEqualTo(PartitionRestoreState.RESTORED);
            });
  }

  @Test
  void shouldReportIdOfClusterChangeCoveringTheGroup() {
    // given
    // two tenants restore concurrently, each under its own cluster change
    final var configuration =
        clusterConfiguration(
            Map.of(GROUP, restoringGroup(), OTHER_GROUP, restoringGroup()),
            Map.of(CLUSTER_CHANGE_ID, Set.of(GROUP), CLUSTER_CHANGE_ID + 1, Set.of(OTHER_GROUP)));

    // when
    final var status = RestoreStatus.of(configuration, OTHER_GROUP).orElseThrow();

    // then
    assertThat(status.changeId()).isEqualTo(CLUSTER_CHANGE_ID + 1);
  }

  @Test
  void shouldReportIdOfClusterChangeRestoringSeveralGroups() {
    // given
    final var configuration =
        clusterConfiguration(
            Map.of(GROUP, restoringGroup(), OTHER_GROUP, restoringGroup()),
            Map.of(CLUSTER_CHANGE_ID, Set.of(GROUP, OTHER_GROUP)));

    // when / then
    assertThat(RestoreStatus.of(configuration, GROUP))
        .map(RestoreStatus::changeId)
        .contains(CLUSTER_CHANGE_ID);
    assertThat(RestoreStatus.of(configuration, OTHER_GROUP))
        .map(RestoreStatus::changeId)
        .contains(CLUSTER_CHANGE_ID);
  }

  @Test
  void shouldReturnEmptyWhenNoClusterChangeCoversTheGroup() {
    // given
    final var configuration =
        clusterConfiguration(
            Map.of(GROUP, restoringGroup()), Map.of(CLUSTER_CHANGE_ID, Set.of(OTHER_GROUP)));

    // when / then
    assertThat(RestoreStatus.of(configuration, GROUP)).isEmpty();
  }

  @Test
  void shouldReturnEmptyForUnknownGroup() {
    // given
    final var configuration =
        clusterConfiguration(
            Map.of(GROUP, restoringGroup()), Map.of(CLUSTER_CHANGE_ID, Set.of(GROUP)));

    // when / then
    assertThat(RestoreStatus.of(configuration, OTHER_GROUP)).isEmpty();
  }

  /** The restore status of {@code group}, run as the cluster change {@link #CLUSTER_CHANGE_ID}. */
  private static Optional<RestoreStatus> statusOf(final PartitionGroupConfiguration group) {
    return RestoreStatus.of(
        clusterConfiguration(Map.of(GROUP, group), Map.of(CLUSTER_CHANGE_ID, Set.of(GROUP))),
        GROUP);
  }

  /**
   * A cluster configuration with the given groups and one pending cluster change per entry of
   * {@code changes}, each running a partition-group phase on the named groups.
   */
  private static CurrentClusterConfiguration clusterConfiguration(
      final Map<String, PartitionGroupConfiguration> groups, final Map<Long, Set<String>> changes) {
    final var pending = new HashMap<Long, PhasedChangePlan>();
    changes.forEach(
        (id, groupIds) -> {
          final var graphs = new HashMap<String, OperationGraph>();
          groupIds.forEach(
              groupId ->
                  graphs.put(
                      groupId,
                      OperationGraph.sequential(
                          List.of(new ModeChangeOperation(BROKER_1, Mode.PROCESSING)))));
          pending.put(
              id, PhasedChangePlan.init(id, List.of(new PartitionGroupPhase(graphs)), STARTED_AT));
        });
    final long nextId = changes.keySet().stream().mapToLong(id -> id + 1).max().orElse(1);
    return new CurrentClusterConfiguration(
        CurrentClusterConfiguration.INITIAL_VERSION,
        GlobalConfiguration.uninitialized(),
        groups,
        new PhasedChangeState(nextId, pending, List.of()));
  }

  private static PartitionGroupConfiguration restoringGroup() {
    return PartitionGroupConfiguration.empty(0)
        .startGraphConfigurationChange(
            OperationGraph.sequential(
                List.of(new PartitionRestoreOperation(BROKER_1, 1, backups(10L)))));
  }

  private static PartitionRestore backups(final long... ids) {
    return PartitionRestore.ofBackups(ids);
  }
}
