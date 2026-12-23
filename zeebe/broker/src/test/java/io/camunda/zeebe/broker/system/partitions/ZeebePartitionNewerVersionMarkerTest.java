/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.logstreams.state.StatePositionSupplier;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.partitions.impl.PartitionTransitionImpl;
import io.camunda.zeebe.broker.system.partitions.impl.StateControllerImpl;
import io.camunda.zeebe.broker.system.partitions.impl.steps.MigrationTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.ZeebeDbPartitionTransitionStep;
import io.camunda.zeebe.broker.test.TestActorSchedulerFactory;
import io.camunda.zeebe.broker.test.TestEngineFactory;
import io.camunda.zeebe.broker.test.TestZeebeDbFactory;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.health.ComponentTreeListener;
import io.camunda.zeebe.util.health.HealthMonitor;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A partition runs on state that the next minor has migrated, as long as that minor's behavior
 * version is not committed. This is the case for a follower that installs a snapshot of a newer
 * leader during a rolling upgrade, and for a broker that starts on such state after a rollback.
 *
 * <p>The partition, its transition with the real {@link ZeebeDbPartitionTransitionStep} and {@link
 * MigrationTransitionStep}, the state controller, the snapshot stores and RocksDB are real. Raft
 * and the partition context are mocks: the test calls the partition's snapshot replication
 * callbacks in the order that Raft calls them on a follower, and receives the snapshot itself.
 *
 * <p>The broker versions are release versions, set on the transition context, because the migrator
 * refuses pre-release versions such as the one of this build.
 */
final class ZeebePartitionNewerVersionMarkerTest {

  @TempDir Path tempDir;

  private ActorScheduler scheduler;
  private final List<Node> nodes = new ArrayList<>();
  private final List<ZeebePartition> partitions = new ArrayList<>();

  @BeforeEach
  void setUp() {
    scheduler = TestActorSchedulerFactory.ofBrokerConfig(new BrokerCfg());
  }

  @AfterEach
  void tearDown() throws Exception {
    partitions.forEach(partition -> closeQuietly(partition.closeAsync()));
    nodes.forEach(node -> closeQuietly(node.controller.closeDb()));
    scheduler.close();
  }

  @Test
  void shouldStayHealthyAfterInstallingSnapshotOfNextMinor() throws IOException {
    // given
    final var snapshot = snapshotMigratedBy(newNode("leader", 1), "8.11.0", "8.12.0");
    final var follower = startPartition(newNode("follower", 2), "8.11.0");
    assertThat(transitionTo(follower, Role.FOLLOWER).outcome())
        .succeedsWithin(Duration.ofSeconds(30));

    // when
    final var afterInstall = installSnapshotAsRaftDoes(follower, snapshot);

    // then
    assertThat(afterInstall.role()).isEqualTo(Role.FOLLOWER);
    assertThat(afterInstall.outcome())
        .as("migration step after the install")
        .succeedsWithin(Duration.ofSeconds(30));
    awaitStaysHealthy(follower);
    assertThat(migratedByVersion(follower.transitionContext.getZeebeDb()))
        .as("migration marker of the next minor")
        .isEqualTo("8.12.0");
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"FOLLOWER", "LEADER"})
  void shouldBecomeHealthyWhenStartingOnStateOfNextMinor(final Role role) throws IOException {
    // given
    final var broker = newNode("broker", 1);
    snapshotMigratedBy(broker, "8.11.0", "8.12.0");
    broker.controller.closeDb().join();

    // when
    final var partition = startPartition(broker, "8.11.0");
    final var firstTransition = transitionTo(partition, role);

    // then
    assertThat(firstTransition.outcome())
        .as("migration step of the first transition")
        .succeedsWithin(Duration.ofSeconds(30));
    awaitHealthy(partition);
    assertThat(migratedByVersion(partition.transitionContext.getZeebeDb()))
        .as("migration marker of the next minor")
        .isEqualTo("8.12.0");
  }

  /** Runs the migration step once per version on the node's state, then takes a snapshot. */
  private PersistedSnapshot snapshotMigratedBy(final Node node, final String... versions) {
    final var context = new TestPartitionTransitionContext();
    context.setZeebeDb(node.controller.recover().join());
    context.setBrokerCfg(new BrokerCfg());
    for (final var version : versions) {
      context.setBrokerVersion(version);
      new MigrationTransitionStep().transitionTo(context, 1, Role.LEADER).join();
    }
    return node.controller.takeTransientSnapshot(0, true).join().persist().join();
  }

  private StepResult transitionTo(final PartitionUnderTest partition, final Role role) {
    final var resultsBefore = partition.migrationStep.resultCount();
    partition.zeebePartition.onNewRole(role, 1);
    return partition.migrationStep.awaitResult(resultsBefore);
  }

  /**
   * Calls the partition before the first chunk and after the snapshot is persisted, as Raft does on
   * a follower, and receives the snapshot in between.
   *
   * @return the migration step's result of the follower transition after the install
   */
  private StepResult installSnapshotAsRaftDoes(
      final PartitionUnderTest partition, final PersistedSnapshot snapshot) {
    final var resultsBefore = partition.migrationStep.resultCount();
    partition.zeebePartition.onSnapshotReplicationStarted();
    Awaitility.await("partition is inactive while the snapshot is received")
        .atMost(Duration.ofSeconds(30))
        .until(() -> partition.zeebePartition.getCurrentRole().join() == Role.INACTIVE);

    receive(snapshot, partition.node.store);
    partition.zeebePartition.onSnapshotReplicationCompleted(1);

    // the first result is the one of the transition to inactive
    return partition.migrationStep.awaitResult(resultsBefore + 1);
  }

  private static void receive(
      final PersistedSnapshot snapshot, final FileBasedSnapshotStore store) {
    final var received = store.newReceivedSnapshot(snapshot.getId()).join();
    try (final var reader = snapshot.newChunkReader()) {
      while (reader.hasNext()) {
        received.apply(reader.next()).join();
      }
    }
    received.persist().join();
  }

  private static void awaitHealthy(final PartitionUnderTest partition) {
    Awaitility.await("partition is healthy")
        .atMost(Duration.ofSeconds(30))
        .until(() -> isHealthy(partition));
  }

  /**
   * Checks the health over a while: a follower is healthy before the install and stays healthy
   * while it receives the snapshot, and a failure of the transition after the install reaches its
   * health only some time after the migration step has run.
   */
  private static void awaitStaysHealthy(final PartitionUnderTest partition) {
    Awaitility.await("partition stays healthy")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(30))
        .until(() -> isHealthy(partition));
  }

  private static boolean isHealthy(final PartitionUnderTest partition) {
    return partition.zeebePartition.getHealthReport().getStatus() == HealthStatus.HEALTHY;
  }

  @SuppressWarnings("unchecked")
  private static String migratedByVersion(final ZeebeDb<?> db) {
    return TestEngineFactory.create()
        .createMigrationStatusReader((ZeebeDb<ZbColumnFamilies>) db)
        .getMigratedByVersion();
  }

  private Node newNode(final String name, final int nodeId) throws IOException {
    final var node = new Node(name, nodeId);
    nodes.add(node);
    return node;
  }

  private PartitionUnderTest startPartition(final Node node, final String brokerVersion) {
    final var partition = new PartitionUnderTest(node, brokerVersion);
    partitions.add(partition.zeebePartition);
    return partition;
  }

  private static void closeQuietly(final ActorFuture<?> closing) {
    try {
      closing.join(30, TimeUnit.SECONDS);
    } catch (final Exception ignored) {
      // best effort, so that the other resources are closed too
    }
  }

  /** The snapshot store and the state of one broker. */
  private final class Node {
    private final FileBasedSnapshotStore store;
    private final StateControllerImpl controller;

    private Node(final String name, final int nodeId) throws IOException {
      final var directory = Files.createDirectories(tempDir.resolve(name));
      store =
          new FileBasedSnapshotStore(
              nodeId,
              1,
              Files.createDirectory(directory.resolve("snapshots")),
              snapshotPath -> SnapshotFilesInfo.none(),
              new SimpleMeterRegistry());
      scheduler.submitActor(store).join();
      controller =
          new StateControllerImpl(
              TestZeebeDbFactory.defaultFactory(),
              store,
              directory.resolve("runtime"),
              position -> Optional.empty(),
              db -> mock(StatePositionSupplier.class),
              store);
    }
  }

  /** A real partition with a transition of the two real steps that open and migrate the state. */
  private final class PartitionUnderTest {
    private final Node node;
    private final TestPartitionTransitionContext transitionContext =
        new TestPartitionTransitionContext();
    private final RecordingStep migrationStep = new RecordingStep(new MigrationTransitionStep());
    private final ZeebePartition zeebePartition;

    private PartitionUnderTest(final Node node, final String brokerVersion) {
      this.node = node;
      final var raft = mock(RaftPartition.class);
      transitionContext.setBrokerCfg(new BrokerCfg());
      transitionContext.setBrokerVersion(brokerVersion);
      transitionContext.setStateController(node.controller);
      transitionContext.setRaftPartition(raft);

      final var transition =
          spy(
              new PartitionTransitionImpl(
                  List.of(new ZeebeDbPartitionTransitionStep(), migrationStep)));
      transition.updateTransitionContext(transitionContext);
      // ZeebePartition passes its mocked context on startup; the transition keeps the real one
      doNothing().when(transition).updateTransitionContext(any());

      final var partitionId = new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1);
      when(raft.componentName()).thenReturn("RaftPartition-1");
      when(raft.getHealthReport()).thenAnswer(invocation -> HealthReport.healthy(raft));
      final var raftServer = mock(RaftPartitionServer.class);
      when(raftServer.setLeadershipTransferCoordinatorCheck(any()))
          .thenReturn(CompletableFuture.completedFuture(null));
      when(raft.getServer()).thenReturn(raftServer);

      final var context = mock(PartitionStartupAndTransitionContextImpl.class);
      when(context.partitionId()).thenReturn(partitionId);
      when(context.getPartitionContext()).thenReturn(context);
      when(context.createTransitionContext()).thenReturn(context);
      when(context.getRaftPartition()).thenReturn(raft);
      when(context.getPartitionAdminControl()).thenReturn(mock(PartitionAdminControl.class));
      when(context.getEngineFactory()).thenReturn(TestEngineFactory.create());
      final BrokerHealthCheckService brokerHealthCheck = mock();
      when(brokerHealthCheck.componentName()).thenReturn("Broker-0");
      when(context.brokerHealthCheckService()).thenReturn(brokerHealthCheck);
      when(context.getComponentTreeListener()).thenReturn(ComponentTreeListener.noop());
      when(context.getPartitionStartupMeterRegistry()).thenReturn(new SimpleMeterRegistry());
      // keep the health monitor that ZeebePartition creates, so that its health report is real
      final var healthMonitor = new AtomicReference<HealthMonitor>();
      doAnswer(invocation -> healthMonitor.getAndSet(invocation.getArgument(0)))
          .when(context)
          .setComponentHealthMonitor(any());
      when(context.getComponentHealthMonitor()).thenAnswer(invocation -> healthMonitor.get());
      when(context.getCurrentRole()).thenAnswer(invocation -> transitionContext.getCurrentRole());

      zeebePartition = new ZeebePartition(context, transition, List.of());
      scheduler.submitActor(zeebePartition).join();
    }
  }

  private record StepResult(Role role, CompletableFuture<Void> outcome) {}

  /** Passes every call to the real step and records the target role and the outcome. */
  private static final class RecordingStep implements PartitionTransitionStep {
    private final PartitionTransitionStep delegate;
    private final List<StepResult> results = new CopyOnWriteArrayList<>();

    private RecordingStep(final PartitionTransitionStep delegate) {
      this.delegate = delegate;
    }

    private int resultCount() {
      return results.size();
    }

    private StepResult awaitResult(final int index) {
      Awaitility.await("result %d of the %s step".formatted(index, delegate.getName()))
          .atMost(Duration.ofSeconds(30))
          .until(() -> results.size() > index);
      return results.get(index);
    }

    @Override
    public void onNewRaftRole(final PartitionTransitionContext context, final Role newRole) {
      delegate.onNewRaftRole(context, newRole);
    }

    @Override
    public ActorFuture<Void> prepareTransition(
        final PartitionTransitionContext context, final long term, final Role targetRole) {
      return delegate.prepareTransition(context, term, targetRole);
    }

    @Override
    public ActorFuture<Void> transitionTo(
        final PartitionTransitionContext context, final long term, final Role targetRole) {
      final var transition = delegate.transitionTo(context, term, targetRole);
      final var outcome = new CompletableFuture<Void>();
      transition.onComplete(
          (ignored, error) -> {
            if (error != null) {
              outcome.completeExceptionally(error);
            } else {
              outcome.complete(null);
            }
          });
      results.add(new StepResult(targetRole, outcome));
      return transition;
    }

    @Override
    public String getName() {
      return delegate.getName();
    }
  }
}
