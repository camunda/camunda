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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector.ExporterInitializationInfo;
import io.camunda.zeebe.broker.exporter.util.ControlledTestExporter;
import io.camunda.zeebe.broker.exporter.util.TestExporterFactory;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.ExporterState;
import io.camunda.zeebe.dynamic.config.state.ExporterState.State;
import io.camunda.zeebe.dynamic.config.state.ExportingConfig;
import io.camunda.zeebe.dynamic.config.state.ExportingState;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.util.jar.ExternalJarRepository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PartitionConfigurationManagerTest {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(PartitionConfigurationManagerTest.class);
  private final TestConcurrencyControl testConcurrencyControl = new TestConcurrencyControl();
  private TestPartitionTransitionContext partitionTransitionContext;
  private PartitionConfigurationManager partitionConfigurationManager;

  @Nested
  final class ExporterDisable {
    private final String exporterId = "exporterA";
    private final DynamicPartitionConfig partitionConfig =
        new DynamicPartitionConfig(
            new ExportingConfig(
                ExportingState.EXPORTING,
                Map.of(exporterId, new ExporterState(0, State.ENABLED, Optional.empty()))));

    @BeforeEach
    void setup() {
      partitionTransitionContext = new TestPartitionTransitionContext();
      partitionTransitionContext.setExporterRepository(new ExporterRepository());
      partitionConfigurationManager =
          new PartitionConfigurationManager(
              LOGGER,
              partitionTransitionContext,
              partitionTransitionContext.getExportedDescriptors(),
              testConcurrencyControl);
    }

    @Test
    void shouldDisableExporterAndUpdateConfigInContext() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.removeExporter(exporterId))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager.disableExporter(exporterId).join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterId)
                  .state())
          .describedAs("Exporter state should be updated in the context")
          .isEqualTo(State.DISABLED);
      verify(mockExporterDirector).removeExporter(exporterId);
    }

    @Test
    void shouldUpdateConfigInContextWhenExporterDirectorIsNotAvailable() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);

      // when
      partitionConfigurationManager.disableExporter(exporterId).join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterId)
                  .state())
          .describedAs("Exporter state should be updated in the context")
          .isEqualTo(State.DISABLED);
    }

    @Test
    void shouldFailFutureIfDisablingExporterFailed() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.removeExporter(exporterId))
          .thenReturn(testConcurrencyControl.failedFuture(new RuntimeException("force fail")));
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when - then
      assertThat(partitionConfigurationManager.disableExporter(exporterId))
          .failsWithin(Duration.ofMillis(100))
          .withThrowableOfType(ExecutionException.class)
          .withMessageContaining("force fail");
    }
  }

  @Nested
  final class ExporterDelete {
    private final String exporterId = "exporterA";
    private final DynamicPartitionConfig partitionConfig =
        new DynamicPartitionConfig(
            new ExportingConfig(
                ExportingState.EXPORTING,
                Map.of(
                    exporterId, new ExporterState(0, State.CONFIG_NOT_FOUND, Optional.empty()))));

    @BeforeEach
    void setup() {
      partitionTransitionContext = new TestPartitionTransitionContext();
      partitionTransitionContext.setExporterRepository(new ExporterRepository());
      partitionConfigurationManager =
          new PartitionConfigurationManager(
              LOGGER,
              partitionTransitionContext,
              partitionTransitionContext.getExportedDescriptors(),
              testConcurrencyControl);
    }

    @Test
    void shouldDeleteExporterAndUpdateConfigInContext() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.removeExporter(exporterId))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager.deleteExporter(exporterId).join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterId))
          .isNull();
      verify(mockExporterDirector).removeExporter(exporterId);
    }

    @Test
    void shouldRemoveExporterFromConfigWhenExporterDirectorIsNotAvailable() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      assertThat(partitionTransitionContext.getDynamicPartitionConfig().exporting().exporters())
          .containsKey(exporterId);

      // when
      partitionConfigurationManager.deleteExporter(exporterId).join();

      // then
      assertThat(partitionTransitionContext.getDynamicPartitionConfig().exporting().exporters())
          .describedAs("Exporter should be removed from the context config")
          .doesNotContainKey(exporterId);
    }

    @Test
    void shouldFailFutureIfDeletingExporterFailed() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.removeExporter(exporterId))
          .thenReturn(testConcurrencyControl.failedFuture(new RuntimeException("force fail")));
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when - then
      assertThat(partitionConfigurationManager.deleteExporter(exporterId))
          .failsWithin(Duration.ofMillis(100))
          .withThrowableOfType(ExecutionException.class)
          .withMessageContaining("force fail");
    }
  }

  @Nested
  final class ExporterEnable {
    private final String exporterIdToEnable = "exporterA";
    private final String validExporterToInitialize = "exporterB";
    private final String exporterWithDifferentType = "exporterC";
    private final String exporterWithCustomExporterFactory = "exporterWithFactory";
    private final String exporterWithSameCustomExporterFactory = "exporterWithFactoryB";
    private final DynamicPartitionConfig partitionConfig =
        new DynamicPartitionConfig(
            new ExportingConfig(
                ExportingState.EXPORTING,
                Map.of(
                    validExporterToInitialize,
                    new ExporterState(0, State.ENABLED, Optional.empty()))));

    @BeforeEach
    void setup() {
      partitionTransitionContext = new TestPartitionTransitionContext();
      partitionTransitionContext.setExporterRepository(getExporterRepository());
      partitionConfigurationManager =
          new PartitionConfigurationManager(
              LOGGER,
              partitionTransitionContext,
              partitionTransitionContext.getExportedDescriptors(),
              testConcurrencyControl);
    }

    private ExporterRepository getExporterRepository() {
      final List<ExporterDescriptor> exporters =
          List.of(
              new ExporterDescriptor(exporterIdToEnable, TestExporterA.class, Map.of()),
              new ExporterDescriptor(validExporterToInitialize, TestExporterA.class, Map.of()),
              new ExporterDescriptor(exporterWithDifferentType, TestExporterC.class, Map.of()),
              new ExporterDescriptor(exporterWithCustomExporterFactory, new TestExporterFactory()),
              new ExporterDescriptor(
                  exporterWithSameCustomExporterFactory, new TestExporterFactory()));
      return new ExporterRepository(exporters, new ExternalJarRepository());
    }

    @Test
    void shouldEnableExporterAndUpdateConfigInContext() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.enableExporter(any(), any(), any()))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager.enableExporter(exporterIdToEnable, 1, null).join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterIdToEnable)
                  .state())
          .describedAs("Exporter state should be updated in the context")
          .isEqualTo(State.ENABLED);
      verify(mockExporterDirector)
          .enableExporter(
              eq(exporterIdToEnable), eq(new ExporterInitializationInfo(1, null)), any());
    }

    @Test
    void shouldEnableExporterWithCustomFactoryAndUpdateConfigInContext() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.enableExporter(any(), any(), any()))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager
          .enableExporter(exporterWithCustomExporterFactory, 1, null)
          .join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterWithCustomExporterFactory)
                  .state())
          .describedAs("Exporter state should be updated in the context")
          .isEqualTo(State.ENABLED);
      verify(mockExporterDirector)
          .enableExporter(
              eq(exporterWithCustomExporterFactory),
              eq(new ExporterInitializationInfo(1, null)),
              any());
    }

    @Test
    void shouldEnableExporterWithTheInitializationFromAnotherExporter() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.enableExporter(any(), any(), any()))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager
          .enableExporter(exporterIdToEnable, 2, validExporterToInitialize)
          .join();

      // then
      final ExporterState exporterState =
          partitionTransitionContext
              .getDynamicPartitionConfig()
              .exporting()
              .exporters()
              .get(exporterIdToEnable);
      assertThat(exporterState)
          .extracting(
              ExporterState::state,
              ExporterState::metadataVersion,
              e -> e.initializedFrom().orElseThrow())
          .describedAs("Exporter state should be updated in the context")
          .contains(State.ENABLED, 2L, validExporterToInitialize);

      verify(mockExporterDirector)
          .enableExporter(
              eq(exporterIdToEnable),
              eq(new ExporterInitializationInfo(2, validExporterToInitialize)),
              any());
    }

    @Test
    void shouldEnableExporterWithCustomFactoryWithTheInitializationFromAnotherExporter() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.enableExporter(any(), any(), any()))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager
          .enableExporter(
              exporterWithCustomExporterFactory, 2, exporterWithSameCustomExporterFactory)
          .join();

      // then
      final ExporterState exporterState =
          partitionTransitionContext
              .getDynamicPartitionConfig()
              .exporting()
              .exporters()
              .get(exporterWithCustomExporterFactory);
      assertThat(exporterState)
          .extracting(
              ExporterState::state,
              ExporterState::metadataVersion,
              e -> e.initializedFrom().orElseThrow())
          .describedAs("Exporter state should be updated in the context")
          .contains(State.ENABLED, 2L, exporterWithSameCustomExporterFactory);

      verify(mockExporterDirector)
          .enableExporter(
              eq(exporterWithCustomExporterFactory),
              eq(new ExporterInitializationInfo(2, exporterWithSameCustomExporterFactory)),
              any());
    }

    @Test
    void shouldUpdateConfigInContextWhenExporterDirectorIsNotAvailable() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);

      // when
      partitionConfigurationManager.enableExporter(exporterIdToEnable, 1, null).join();

      // then
      assertThat(
              partitionTransitionContext
                  .getDynamicPartitionConfig()
                  .exporting()
                  .exporters()
                  .get(exporterIdToEnable)
                  .state())
          .describedAs("Exporter state should be updated in the context")
          .isEqualTo(State.ENABLED);
    }

    @Test
    void shouldFailFutureIfEnablingExporterFailed() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.enableExporter(any(), any(), any()))
          .thenReturn(testConcurrencyControl.failedFuture(new RuntimeException("force fail")));
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when - then
      assertThat(partitionConfigurationManager.enableExporter(exporterIdToEnable, 1, null))
          .failsWithin(Duration.ofMillis(100))
          .withThrowableOfType(ExecutionException.class)
          .withMessageContaining("force fail");
    }

    @Test
    void shouldFailWhenExporterDescriptorIsNotAvailable() {
      // when
      final var result = partitionConfigurationManager.enableExporter("invalid-id", 1, null);

      // then
      assertThat(result)
          .failsWithin(Duration.ofMillis(100))
          .withThrowableThat()
          .withMessageContaining("Exporter configuration of 'invalid-id' not found");
    }

    @Test
    void shouldFailWhenExporterToInitializeFromDoesNotExist() {
      // when
      final var result =
          partitionConfigurationManager.enableExporter(exporterIdToEnable, 1, "invalid-id");

      // then
      assertThat(result)
          .failsWithin(Duration.ofMillis(100))
          .withThrowableThat()
          .withMessageContaining("Exporter configuration of 'invalid-id' not found");
    }

    @Test
    void shouldFailIfExporterToInitializeFromIsNotSameType() {
      // when
      final var result =
          partitionConfigurationManager.enableExporter(
              exporterIdToEnable, 1, exporterWithDifferentType);

      // then
      assertThat(result)
          .failsWithin(Duration.ofMillis(100))
          .withThrowableThat()
          .withMessageContaining(
              "Exporter 'exporterA' is not of the same type as exporter 'exporterC'");
    }

    private static final class TestExporterA implements Exporter {
      @Override
      public void export(final Record<?> record) {}
    }

    private static final class TestExporterC implements Exporter {
      @Override
      public void export(final Record<?> record) {}
    }
  }

  @Nested
  final class SetExportingState {
    private final DynamicPartitionConfig partitionConfig =
        new DynamicPartitionConfig(
            new ExportingConfig(
                ExportingState.EXPORTING,
                Map.of("exporterA", new ExporterState(0, State.ENABLED, Optional.empty()))));

    @BeforeEach
    void setup() {
      partitionTransitionContext = new TestPartitionTransitionContext();
      partitionTransitionContext.setExporterRepository(new ExporterRepository());
      partitionConfigurationManager =
          new PartitionConfigurationManager(
              LOGGER,
              partitionTransitionContext,
              partitionTransitionContext.getExportedDescriptors(),
              testConcurrencyControl);
    }

    @ParameterizedTest
    @EnumSource(
        value = ExportingState.class,
        names = {"PAUSED", "SOFT_PAUSED", "EXPORTING"})
    void shouldUpdateExporterDirectorAndConfigInContext(final ExportingState exportingState) {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      final ActorFuture<Void> completedFuture = testConcurrencyControl.createCompletedFuture();
      when(mockExporterDirector.pauseExporting()).thenReturn(completedFuture);
      when(mockExporterDirector.softPauseExporting()).thenReturn(completedFuture);
      when(mockExporterDirector.resumeExporting()).thenReturn(completedFuture);
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager.setExportingState(exportingState).join();

      // then
      assertThat(partitionTransitionContext.getDynamicPartitionConfig().exporting().state())
          .isEqualTo(exportingState);
      switch (exportingState) {
        case PAUSED -> verify(mockExporterDirector).pauseExporting();
        case SOFT_PAUSED -> verify(mockExporterDirector).softPauseExporting();
        case EXPORTING -> verify(mockExporterDirector).resumeExporting();
        default -> throw new AssertionError("Unexpected exporting state: " + exportingState);
      }
    }

    @Test
    void shouldUpdateConfigInContextWhenExporterDirectorIsNotAvailable() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);

      // when
      partitionConfigurationManager.setExportingState(ExportingState.PAUSED).join();

      // then
      assertThat(partitionTransitionContext.getDynamicPartitionConfig().exporting().state())
          .isEqualTo(ExportingState.PAUSED);
    }

    @Test
    void shouldFailFutureIfSettingStateFailed() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.pauseExporting())
          .thenReturn(testConcurrencyControl.failedFuture(new RuntimeException("force fail")));
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when - then
      assertThat(partitionConfigurationManager.setExportingState(ExportingState.PAUSED))
          .failsWithin(Duration.ofMillis(100))
          .withThrowableOfType(ExecutionException.class)
          .withMessageContaining("force fail");
    }

    @Test
    void shouldFailFutureWhenTargetStateIsUnknown() {
      // given
      partitionTransitionContext.setDynamicPartitionConfig(partitionConfig);
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when - then
      assertThat(partitionConfigurationManager.setExportingState(ExportingState.UNKNOWN))
          .failsWithin(Duration.ofMillis(100))
          .withThrowableOfType(ExecutionException.class)
          .withMessageContaining("Expected exporting state to be a valid value");
    }
  }

  @Nested
  final class ExporterRestart {
    private final String exporterId = "exporterA";
    private ExporterRepository exporterRepository;

    @BeforeEach
    void setup() {
      exporterRepository =
          new ExporterRepository(
              List.of(new ExporterDescriptor(exporterId, ControlledTestExporter.class, Map.of())),
              new ExternalJarRepository());
      partitionTransitionContext = new TestPartitionTransitionContext();
      partitionTransitionContext.setExporterRepository(exporterRepository);
      partitionConfigurationManager =
          new PartitionConfigurationManager(
              LOGGER,
              partitionTransitionContext,
              partitionTransitionContext.getExportedDescriptors(),
              testConcurrencyControl);
    }

    @Test
    void shouldRestartExporterWithItsReplacedDescriptor() throws Exception {
      // given
      final var replaced = exporterRepository.replaceArguments(exporterId, Map.of("key", "new"));
      final ExporterDirector mockExporterDirector = mock(ExporterDirector.class);
      when(mockExporterDirector.restartExporter(any(), any()))
          .thenReturn(testConcurrencyControl.createCompletedFuture());
      partitionTransitionContext.setExporterDirector(mockExporterDirector);

      // when
      partitionConfigurationManager.restartExporter(exporterId).join();

      // then
      verify(mockExporterDirector).restartExporter(eq(exporterId), same(replaced));
    }

    @Test
    void shouldSucceedWhenExporterDirectorIsNotAvailable() {
      // when
      final var result = partitionConfigurationManager.restartExporter(exporterId);

      // then
      assertThat(result).succeedsWithin(Duration.ofMillis(100));
    }

    @Test
    void shouldFailWhenExporterDescriptorIsNotAvailable() {
      // when
      final var result = partitionConfigurationManager.restartExporter("invalid-id");

      // then
      assertThat(result)
          .failsWithin(Duration.ofMillis(100))
          .withThrowableThat()
          .withMessageContaining("Exporter configuration of 'invalid-id' not found");
    }
  }
}
