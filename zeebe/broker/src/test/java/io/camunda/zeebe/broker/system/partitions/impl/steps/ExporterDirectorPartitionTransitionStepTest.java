/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.exporter.stream.CommonBackupPositionSource;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirectorContext;
import io.camunda.zeebe.broker.exporter.stream.ExporterPhase;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ExportingCfg;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldCloseService;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldDoNothing;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldInstallService;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.ExporterState;
import io.camunda.zeebe.dynamic.config.state.ExporterState.State;
import io.camunda.zeebe.dynamic.config.state.ExportingConfig;
import io.camunda.zeebe.dynamic.config.state.ExportingState;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import io.camunda.zeebe.util.health.HealthMonitor;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.EnumSource;

class ExporterDirectorPartitionTransitionStepTest {

  final TestPartitionTransitionContext transitionContext = new TestPartitionTransitionContext();

  final ActorSchedulingService actorSchedulingService = mock(ActorSchedulingService.class);
  final ExporterRepository exporterRepository = mock(ExporterRepository.class);
  final ExporterDirector exporterDirectorFromPrevRole = mock(ExporterDirector.class);
  private ExporterDirectorPartitionTransitionStep step;

  @BeforeEach
  void setup() {
    transitionContext.setLogStream(mock(LogStream.class));
    transitionContext.setComponentHealthMonitor(mock(HealthMonitor.class));

    when(exporterRepository.getExporters()).thenReturn(Map.of());
    transitionContext.setExporterRepository(exporterRepository);
    transitionContext.setDynamicPartitionConfig(DynamicPartitionConfig.init());

    when(actorSchedulingService.submitActor(any(), any()))
        .thenReturn(TestActorFuture.completedFuture(null));
    transitionContext.setActorSchedulingService(actorSchedulingService);
    transitionContext.setBrokerCfg(new BrokerCfg());

    final var clusterConfigurationService = mock(ClusterConfigurationService.class);
    when(clusterConfigurationService.getCurrentClusterConfiguration())
        .thenReturn(
            CurrentClusterConfiguration.init()
                .updateGlobalConfiguration(
                    global -> global.setClusterId("gossip-resolved-cluster-id")));
    transitionContext.setClusterConfigurationService(clusterConfigurationService);

    final var raftPartition = mock(RaftPartition.class);
    final var raftPartitionConfig = new RaftPartitionConfig();
    when(raftPartition.getPartitionConfig()).thenReturn(raftPartitionConfig);
    transitionContext.setRaftPartition(raftPartition);

    when(exporterDirectorFromPrevRole.closeAsync())
        .thenReturn(TestActorFuture.completedFuture(null));

    step = new ExporterDirectorPartitionTransitionStep();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldCloseService.class)
  void shouldCloseExistingStreamProcessor(final Role currentRole, final Role targetRole) {
    // given
    initializeContext(currentRole);

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();

    // then
    assertThat(transitionContext.getExporterDirector()).isNull();
    verify(exporterDirectorFromPrevRole).closeAsync();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldInstallService.class)
  void shouldInstallExporterDirector(final Role currentRole, final Role targetRole) {
    // given
    initializeContext(currentRole);

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getExporterDirector())
        .isNotNull()
        .isNotEqualTo(exporterDirectorFromPrevRole);
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldDoNothing.class)
  void shouldNotInstallExporterDirector(final Role currentRole, final Role targetRole) {
    // given
    initializeContext(currentRole);
    final var existingExporterDirector = transitionContext.getExporterDirector();

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getExporterDirector()).isEqualTo(existingExporterDirector);
    verify(exporterDirectorFromPrevRole, never()).closeAsync();
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"FOLLOWER", "LEADER", "CANDIDATE"})
  void shouldCloseWhenTransitionToInactive(final Role currentRole) {
    // given
    initializeContext(currentRole);

    // when
    transitionTo(Role.INACTIVE);

    // then
    assertThat(transitionContext.getExporterDirector()).isNull();
    verify(exporterDirectorFromPrevRole).closeAsync();
  }

  @Test
  void shouldUseLatestConfigWhenInstallingExporterDirector() {
    // given
    final String enabledExporterId = "expA";
    final String disabledExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, disabledExporterId, State.DISABLED);

    setExportersInContext(enabledExporterId, disabledExporterId, exporterConfig);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    assertThat(
            capturedContext.get().getDescriptors().keySet().stream().map(ExporterDescriptor::getId))
        .containsExactly(enabledExporterId);
  }

  @Test
  void shouldCreateDescriptorsForConfigNotFoundExporters() {
    // given
    final String enabledExporterId = "expA";
    final String configNotFoundExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(
            enabledExporterId, State.ENABLED, configNotFoundExporterId, State.CONFIG_NOT_FOUND);

    final Map<String, ExporterDescriptor> exporters =
        Map.of(enabledExporterId, new ExporterDescriptor(enabledExporterId));
    when(exporterRepository.getExporters()).thenReturn(exporters);
    transitionContext.setDynamicPartitionConfig(exporterConfig);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    assertThat(
            capturedContext.get().getDescriptors().keySet().stream().map(ExporterDescriptor::getId))
        .containsExactlyInAnyOrder(enabledExporterId, configNotFoundExporterId);
  }

  @Test
  void shouldRemoveExporterIfConfigChangedConcurrently() {
    // given
    final String enabledExporterId = "expA";
    final String disabledExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, disabledExporterId, State.ENABLED);

    setExportersInContext(enabledExporterId, disabledExporterId, exporterConfig);

    final var mockedExporterDirector = mock(ExporterDirector.class);
    final var startingFuture = new TestActorFuture<Void>();
    when(mockedExporterDirector.startAsync(any())).thenReturn(startingFuture);
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER);

    final var updatedConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, disabledExporterId, State.DISABLED);
    transitionContext.setDynamicPartitionConfig(updatedConfig);
    startingFuture.complete(null);

    // then
    verify(mockedExporterDirector, timeout(1000)).removeExporter(disabledExporterId);
    verify(mockedExporterDirector, never()).removeExporter(enabledExporterId);
  }

  @Test
  void shouldDeleteExporterIfConfigChangedConcurrently() {
    // given
    final String enabledExporterId = "expA";
    final String toBeDeletedExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, toBeDeletedExporterId, State.ENABLED);

    setExportersInContext(enabledExporterId, toBeDeletedExporterId, exporterConfig);

    final var mockedExporterDirector = mock(ExporterDirector.class);
    final var startingFuture = new TestActorFuture<Void>();
    when(mockedExporterDirector.startAsync(any())).thenReturn(startingFuture);
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER);

    // new config removes expB entirely
    final var updatedConfig =
        new DynamicPartitionConfig(
            new ExportingConfig(
                ExportingState.EXPORTING,
                Map.of(enabledExporterId, new ExporterState(0, State.ENABLED, Optional.empty()))));
    transitionContext.setDynamicPartitionConfig(updatedConfig);
    startingFuture.complete(null);

    // then
    verify(mockedExporterDirector, timeout(1000)).removeExporter(toBeDeletedExporterId);
    verify(mockedExporterDirector, never()).removeExporter(enabledExporterId);
  }

  @Test
  void shouldNotRemoveStateOfConfigNotFoundExporter() {
    // given - expB's static config was removed; it is tracked with CONFIG_NOT_FOUND
    final String configuredExporterId = "expA";
    final String configNotFoundExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(
            configuredExporterId, State.ENABLED, configNotFoundExporterId, State.CONFIG_NOT_FOUND);

    // expB is absent from the repository because its static config was removed
    final Map<String, ExporterDescriptor> exporters =
        Map.of(configuredExporterId, new ExporterDescriptor(configuredExporterId));
    when(exporterRepository.getExporters()).thenReturn(exporters);
    transitionContext.setDynamicPartitionConfig(exporterConfig);

    final var mockedExporterDirector = mock(ExporterDirector.class);
    when(mockedExporterDirector.startAsync(any()))
        .thenReturn(TestActorFuture.completedFuture(null));
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when - director starts with no concurrent config change
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then - expB's persisted state (position, metadata) must not be deleted
    verify(mockedExporterDirector, never()).removeExporter(configNotFoundExporterId);
    verify(mockedExporterDirector, never()).removeExporter(configuredExporterId);
  }

  @Test
  void shouldEnableExporterIfConfigChangedConcurrently() {
    // given
    final String enabledExporterId = "expA";
    final String reEnabledExporterId = "expB";
    final var exporterConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, reEnabledExporterId, State.DISABLED);

    setExportersInContext(enabledExporterId, reEnabledExporterId, exporterConfig);

    final var mockedExporterDirector = mock(ExporterDirector.class);
    final var startingFuture = new TestActorFuture<Void>();
    when(mockedExporterDirector.startAsync(any())).thenReturn(startingFuture);
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER);

    final var updatedConfig =
        getExporterConfig(enabledExporterId, State.ENABLED, reEnabledExporterId, State.ENABLED);
    transitionContext.setDynamicPartitionConfig(updatedConfig);
    startingFuture.complete(null);

    // then
    verify(mockedExporterDirector, timeout(1000))
        .enableExporter(eq(reEnabledExporterId), any(), any());
  }

  @Test
  void shouldRestartExporterIfArgumentsWereReplacedConcurrently() {
    // given
    final String exporterId = "expA";
    final var started = new ExporterDescriptor(exporterId);
    when(exporterRepository.getExporters()).thenReturn(Map.of(exporterId, started));
    transitionContext.setDynamicPartitionConfig(
        getExporterConfig(exporterId, State.ENABLED, "expB", State.DISABLED));

    final var mockedExporterDirector = mock(ExporterDirector.class);
    final var startingFuture = new TestActorFuture<Void>();
    when(mockedExporterDirector.startAsync(any())).thenReturn(startingFuture);
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER);

    final var replaced = started.withArguments(Map.of("key", "new"));
    when(exporterRepository.getExporters()).thenReturn(Map.of(exporterId, replaced));
    startingFuture.complete(null);

    // then
    verify(mockedExporterDirector, timeout(1000)).restartExporter(eq(exporterId), same(replaced));
  }

  @Test
  void shouldNotRestartExporterIfArgumentsWereNotReplaced() {
    // given
    final String exporterId = "expA";
    when(exporterRepository.getExporters())
        .thenReturn(Map.of(exporterId, new ExporterDescriptor(exporterId)));
    transitionContext.setDynamicPartitionConfig(
        getExporterConfig(exporterId, State.ENABLED, "expB", State.DISABLED));

    final var mockedExporterDirector = mock(ExporterDirector.class);
    when(mockedExporterDirector.startAsync(any()))
        .thenReturn(TestActorFuture.completedFuture(null));
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep((ctx, phase) -> mockedExporterDirector);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    verify(mockedExporterDirector, never()).restartExporter(any(), any());
  }

  @ParameterizedTest
  @EnumSource(ExportingState.class)
  void shouldSeedExporterPhaseFromDynamicConfigOnOpen(final ExportingState exportingState) {
    // given - a partition (re)opening its exporter director, e.g. on broker restart or on a
    // replica that joins after a pause was applied - sees the exporting state dynamic config
    // already has, not some broker-local default
    transitionContext.setDynamicPartitionConfig(
        new DynamicPartitionConfig(new ExportingConfig(exportingState, Map.of())));

    final AtomicReference<ExporterPhase> capturedPhase = new AtomicReference<>();
    final var mockedExporterDirector = mock(ExporterDirector.class);
    when(mockedExporterDirector.startAsync(any()))
        .thenReturn(TestActorFuture.completedFuture(null));
    final var exporterDirectorStep =
        new ExporterDirectorPartitionTransitionStep(
            (ctx, phase) -> {
              capturedPhase.set(phase);
              return mockedExporterDirector;
            });

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    final var expectedPhase = ExporterPhase.from(exportingState);
    assertThat(capturedPhase.get()).isEqualTo(expectedPhase);
    switch (expectedPhase) {
      case PAUSED -> verify(mockedExporterDirector).pauseExporting();
      case SOFT_PAUSED -> verify(mockedExporterDirector).softPauseExporting();
      default -> verify(mockedExporterDirector).resumeExporting();
    }
  }

  @Test
  void shouldUseGossipResolvedClusterIdEvenWhenStaticConfigDiffers() {
    // given - the static broker config disagrees with the gossip-resolved cluster topology
    // (e.g. this broker joined an existing cluster without an explicit clusterId configured)
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setClusterId("locally-configured-candidate-id");
    transitionContext.setBrokerCfg(brokerCfg);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then - the exporter observes the cluster-wide agreed id, not the diverged local candidate
    assertThat(capturedContext.get().getClusterId()).isEqualTo("gossip-resolved-cluster-id");
  }

  @Test
  void shouldWireCommonBackupPositionSourceForLeaderWhenExportOnlyBackedUpRecordsEnabled() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setExporting(new ExportingCfg(null, null, 100_000, true));
    transitionContext.setBrokerCfg(brokerCfg);

    final var brokerClient = mock(BrokerClient.class);
    when(brokerClient.getTopologyManager()).thenReturn(mock(BrokerTopologyManager.class));
    transitionContext.setBrokerClient(brokerClient);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    assertThat(capturedContext.get().getBackedUpPositionSource())
        .isInstanceOf(CommonBackupPositionSource.class);
  }

  @Test
  void shouldNotWireBackedUpPositionSourceWhenExportOnlyBackedUpRecordsDisabled() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setExporting(new ExportingCfg(null, null, 100_000, false));
    transitionContext.setBrokerCfg(brokerCfg);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.LEADER).join();

    // then
    assertThat(capturedContext.get().getBackedUpPositionSource()).isNull();
  }

  @Test
  void shouldNotWireBackedUpPositionSourceForFollower() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setExporting(new ExportingCfg(null, null, 100_000, true));
    transitionContext.setBrokerCfg(brokerCfg);

    final AtomicReference<ExporterDirectorContext> capturedContext = new AtomicReference<>();
    final var exporterDirectorStep = getExporterDirectorPartitionTransitionStep(capturedContext);

    // when
    exporterDirectorStep.prepareTransition(transitionContext, 1, Role.FOLLOWER).join();
    exporterDirectorStep.transitionTo(transitionContext, 1, Role.FOLLOWER).join();

    // then
    assertThat(capturedContext.get().getBackedUpPositionSource()).isNull();
  }

  private void setExportersInContext(
      final String enabledExporterId,
      final String disabledExporterId,
      final DynamicPartitionConfig exporterConfig) {
    final Map<String, ExporterDescriptor> exporters =
        Map.of(
            enabledExporterId,
            new ExporterDescriptor(enabledExporterId),
            disabledExporterId,
            new ExporterDescriptor(disabledExporterId));
    when(exporterRepository.getExporters()).thenReturn(exporters);
    transitionContext.setDynamicPartitionConfig(exporterConfig);
  }

  private ExporterDirectorPartitionTransitionStep getExporterDirectorPartitionTransitionStep(
      final AtomicReference<ExporterDirectorContext> capturedContext) {
    final BiFunction<ExporterDirectorContext, ExporterPhase, ExporterDirector> exporterBuilder =
        (context, phase) -> {
          capturedContext.set(context);
          final var mockedExporterDirector = mock(ExporterDirector.class);
          when(mockedExporterDirector.startAsync(any()))
              .thenReturn(TestActorFuture.completedFuture(null));
          return mockedExporterDirector;
        };

    final var exporterDirectorStep = new ExporterDirectorPartitionTransitionStep(exporterBuilder);
    return exporterDirectorStep;
  }

  private DynamicPartitionConfig getExporterConfig(
      final String exporterOne,
      final State exporterOneState,
      final String exporterTwo,
      final State exporterTwoState) {
    return new DynamicPartitionConfig(
        new ExportingConfig(
            ExportingState.EXPORTING,
            Map.of(
                exporterOne,
                new ExporterState(0, exporterOneState, Optional.empty()),
                exporterTwo,
                new ExporterState(0, exporterTwoState, Optional.empty()))));
  }

  private void initializeContext(final Role currentRole) {
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setExporterDirector(exporterDirectorFromPrevRole);
    }
  }

  private void transitionTo(final Role role) {
    step.prepareTransition(transitionContext, 1, role).join();
    step.transitionTo(transitionContext, 1, role).join();
    transitionContext.setCurrentRole(role);
  }
}
