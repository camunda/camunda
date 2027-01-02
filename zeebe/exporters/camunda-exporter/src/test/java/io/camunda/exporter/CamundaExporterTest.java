/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.CacheLoader;
import io.camunda.exporter.adapters.ClientAdapter;
import io.camunda.exporter.cache.ExporterEntityCacheProvider;
import io.camunda.exporter.cache.form.CachedFormEntity;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.ExportHandler;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.exporter.tasks.incident.IncidentQueueState;
import io.camunda.search.schema.SearchEngineClient;
import io.camunda.search.test.utils.TestObjectMapper;
import io.camunda.webapps.schema.descriptors.index.AuditLogCleanupIndex;
import io.camunda.webapps.schema.descriptors.index.HistoryDeletionIndex;
import io.camunda.webapps.schema.entities.usertask.TaskEntity.TaskImplementation;
import io.camunda.zeebe.exporter.common.cache.batchoperation.CachedBatchOperationEntity;
import io.camunda.zeebe.exporter.common.cache.decisionRequirements.CachedDecisionRequirementsEntity;
import io.camunda.zeebe.exporter.common.cache.process.CachedProcessEntity;
import io.camunda.zeebe.exporter.test.ExporterTestConfiguration;
import io.camunda.zeebe.exporter.test.ExporterTestContext;
import io.camunda.zeebe.exporter.test.ExporterTestController;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

final class CamundaExporterTest {
  private final MockedStatic<ClientAdapter> mockedClientAdapterFactory =
      Mockito.mockStatic(ClientAdapter.class);

  private final TargetIndexLocator targetIndexLocator = new TargetIndexLocator();
  private final ExporterResourceProvider resourceProvider =
      spy(new DefaultExporterResourceProvider());
  private final ExporterConfiguration configuration = new ExporterConfiguration();
  private final ExporterTestContext testContext =
      new ExporterTestContext()
          .setConfiguration(new ExporterTestConfiguration<>("test", configuration));
  private final ExporterTestController testController = new ExporterTestController();
  private ClientAdapter stubbedClientAdapterInUse;

  @SuppressWarnings("FieldCanBeLocal")
  @AutoClose
  private CamundaExporter exporter;

  @BeforeEach
  void beforeEach() {
    stubbedClientAdapterInUse = new StubClientAdapter();
    mockedClientAdapterFactory
        .when(() -> ClientAdapter.of(configuration.getConnect()))
        .thenReturn(stubbedClientAdapterInUse);
    doReturn(List.of(new HistoryDeletionIndex("", true), new AuditLogCleanupIndex("", true)))
        .when(resourceProvider)
        .getIndexDescriptors();
    doReturn(emptyList()).when(resourceProvider).getIndexTemplateDescriptors();
    configuration.setCreateSchema(false);
  }

  @AfterEach
  void tearDown() {
    mockedClientAdapterFactory.close();
  }

  @Test
  void shouldHaveAllHandlerValueTypesRegisteredInExporterFilter() {
    // given
    final var config = new ExporterConfiguration();
    // enable audit log and batch operation export to include their handlers
    config.getAuditLog().setEnabled(true);
    config.getBatchOperation().setExportItemsOnCreation(true);

    final var provider = new DefaultExporterResourceProvider();
    provider.init(
        config,
        mock(ExporterEntityCacheProvider.class),
        new ExporterTestContext().setPartitionId(1),
        new ExporterMetadata(TestObjectMapper.objectMapper()),
        TestObjectMapper.objectMapper());

    // when
    final var handlers = provider.getExportHandlers();
    final var handlerValueTypes =
        handlers.stream().map(ExportHandler::getHandledValueType).distinct().toList();

    // then
    final var filter = new CamundaExporter.CamundaExporterRecordFilter();
    assertSoftly(
        softly -> {
          for (final var valueType : handlerValueTypes) {
            softly
                .assertThat(filter.acceptValue(valueType))
                .as(
                    """
                        ValueType '%s' is used by one or more handlers but not registered in 'CamundaExporter.CamundaExporterRecordFilter#VALUE_TYPES_2_EXPORT'.

                        This will cause records of this type to be filtered out before reaching the handler,
                        resulting in missing data in the search indices.

                        Fix: Add 'ValueType.%s' to the 'VALUE_TYPES_2_EXPORT' Set in 'CamundaExporter.CamundaExporterRecordFilter'""",
                    valueType, valueType.name())
                .isTrue();
          }
        });
  }

  private static final class NoopExporterEntityCacheProvider
      implements ExporterEntityCacheProvider {

    @Override
    public CacheLoader<String, CachedBatchOperationEntity> getBatchOperationCacheLoader(
        final String batchOperationIndexName) {
      return k -> null;
    }

    @Override
    public CacheLoader<Long, CachedProcessEntity> getProcessCacheLoader(
        final String processIndexName,
        final io.camunda.zeebe.exporter.common.extensionproperty.ExtensionPropertyConfiguration
            extensionPropertiesConfiguration) {
      return k -> null;
    }

    @Override
    public CacheLoader<Long, CachedDecisionRequirementsEntity> getDecisionRequirementsCacheLoader(
        final String decisionIndexName) {
      return k -> null;
    }

    @Override
    public CacheLoader<String, CachedFormEntity> getFormCacheLoader(final String formIndexName) {
      return k -> null;
    }
  }

  private static final class StubClientAdapter implements ClientAdapter {
    private final ExporterEntityCacheProvider entityCacheProvider =
        new NoopExporterEntityCacheProvider();
    private final SearchEngineClient client =
        mock(
            SearchEngineClient.class,
            Mockito.withSettings().defaultAnswer(Answers.RETURNS_SMART_NULLS));

    @Override
    public ObjectMapper objectMapper() {
      return TestObjectMapper.objectMapper();
    }

    @Override
    public SearchEngineClient getSearchEngineClient() {
      return client;
    }

    @Override
    public BatchRequest createBatchRequest() {
      return mock(BatchRequest.class, Mockito.withSettings().defaultAnswer(Answers.RETURNS_SELF));
    }

    @Override
    public ExporterEntityCacheProvider getExporterEntityCacheProvider() {
      return entityCacheProvider;
    }

    @Override
    public void close() {}
  }

  private static final class MutableClock implements InstantSource {
    private long millis;

    MutableClock(final long initialMillis) {
      millis = initialMillis;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis);
    }

    void advance(final long addMillis) {
      millis += addMillis;
    }
  }

  @Nested
  final class OpenTest {
    @Test
    void shouldDeserializeMetadataOnOpen() {
      // given
      final var expected = new ExporterMetadata(TestObjectMapper.objectMapper());
      final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
      exporter = new CamundaExporter(targetIndexLocator, resourceProvider, metadata);
      expected.setIncidentQueueState(IncidentQueueState.of(3L));
      expected.setFirstUserTaskKey(TaskImplementation.JOB_WORKER, 5);
      expected.setFirstUserTaskKey(TaskImplementation.ZEEBE_USER_TASK, 5);
      metadata.setIncidentQueueState(IncidentQueueState.none());
      metadata.setFirstUserTaskKey(TaskImplementation.JOB_WORKER, -1);
      metadata.setFirstUserTaskKey(TaskImplementation.ZEEBE_USER_TASK, -1);
      testController.updateLastExportedRecordPosition(-1, expected.serialize());

      // when
      exporter.configure(testContext);
      exporter.open(testController);

      // then
      assertThat(metadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3L));
      assertThat(metadata.getFirstUserTaskKey(TaskImplementation.JOB_WORKER)).isEqualTo(5);
      assertThat(metadata.getFirstUserTaskKey(TaskImplementation.ZEEBE_USER_TASK)).isEqualTo(5);
    }
  }

  @Nested
  final class FlushTest {
    @Test
    void shouldUpdateMetadataOnFlush() {
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setDelay(1);

      // given
      final var expected = new ExporterMetadata(TestObjectMapper.objectMapper());
      exporter = new CamundaExporter(targetIndexLocator, resourceProvider, expected);

      expected.setIncidentQueueState(IncidentQueueState.of(5L));
      expected.setFirstUserTaskKey(TaskImplementation.JOB_WORKER, 10);
      expected.setFirstUserTaskKey(TaskImplementation.ZEEBE_USER_TASK, 10);

      // when
      exporter.configure(testContext);
      exporter.open(testController);

      clock.advance(1001);
      testController.runScheduledTasks(Duration.ofHours(1));

      // then
      final var actual = new ExporterMetadata(TestObjectMapper.objectMapper());
      testController.readMetadata().ifPresent(actual::deserialize);
      assertThat(actual.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(5L));
      assertThat(actual.getFirstUserTaskKey(TaskImplementation.JOB_WORKER)).isEqualTo(10);
      assertThat(actual.getFirstUserTaskKey(TaskImplementation.ZEEBE_USER_TASK)).isEqualTo(10);
    }
  }

  @Nested
  final class ScheduledFlushTest {

    private final ProtocolFactory protocolFactory = new ProtocolFactory();

    private Record<?> stubRecord() {
      return protocolFactory.generateRecord(ValueType.VARIABLE);
    }

    @Test
    void shouldScheduleInitialFlushAtConfiguredDelay() {
      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setDelay(5);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));

      // when
      exporter.configure(testContext);
      exporter.open(testController);

      // then — delay(5) means 5 seconds, not 5 milliseconds
      final var tasks = testController.getScheduledTasks();
      assertThat(tasks).hasSize(1);
      assertThat(tasks.getFirst().getDelay()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void shouldNotFlushBeforeDelayElapses() {
      // given — use a controllable clock so we can verify timing
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      // bulk size = 1 so that export() triggers an immediate size-based flush,
      // which sets lastFlushTimestamp without needing the scheduled task to flush
      configuration.getBulk().setSize(1);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      // export at t=500 — triggers immediate size-based flush, setting lastFlushTimestamp=500
      clock.advance(500);
      exporter.export(stubRecord());

      // run the scheduled task at t=800 — only 300ms since last flush, guard should skip
      clock.advance(300);
      testController.runScheduledTasks(Duration.ofSeconds(2));

      // then — the rescheduled task should have the remaining 700ms delay
      final var tasks = testController.getScheduledTasks();
      final var lastTask = tasks.getLast();
      assertThat(lastTask.getDelay()).isEqualTo(Duration.ofMillis(700));
    }

    @Test
    void shouldFlushWhenExportIfDelayElapsed() {
      // given — use a controllable clock so we can verify timing
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      // bulk size = 10 so that a single export does NOT trigger a size-based flush;
      // flushing only happens via the scheduled task
      configuration.getBulk().setSize(10);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      // export at t=500 — batch size < 10, no size-based flush
      clock.advance(500);
      final var record1 =
          protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(1L));
      exporter.export(record1);

      // advance clock to trigger scheduled flush task at t=1000
      clock.advance(500);
      testController.runScheduledTasks(Duration.ofSeconds(1));

      // then — validate record1 was exported (position updated after timed flush)
      assertThat(testController.getPosition())
          .as("Record1 should have been flushed and position updated")
          .isEqualTo(record1.getPosition());

      // advance clock beyond delay to exceed the flush duration
      clock.advance(1001);

      // next export record with a higher position
      // batch size still < 10, but clock has advanced, so should flush
      final var record2 =
          protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(2L));
      exporter.export(record2);

      // then — validate record2 was exported (position updated after flush)
      assertThat(testController.getPosition())
          .as("Record2 should have been flushed and position updated")
          .isEqualTo(record2.getPosition());
    }

    @Test
    void shouldKeepStableDelayAcrossMultipleFlushCycles() {
      // Regression test: the rescheduled flush delay must remain stable across
      // repeated flush cycles and not degrade to zero.

      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setSize(1); // every export() triggers size-based flush
      configuration.getBulk().setDelay(1); // 1 second
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      // when — four cycles of: advance 500ms, export (size flush), advance 500ms, run tasks
      for (int cycle = 0; cycle < 4; cycle++) {
        clock.advance(500);
        exporter.export(stubRecord()); // size-based flush, sets lastFlushTimestamp
        clock.advance(500);
        testController.runScheduledTasks(Duration.ofHours(1));

        // then — every cycle must retain a stable 500ms delay
        final var tasks = testController.getScheduledTasks();
        assertThat(tasks.getLast().getDelay())
            .as("Rescheduled delay in cycle %d must not degrade", cycle)
            .isEqualTo(Duration.ofMillis(500));
      }
    }

    @Test
    void shouldKeepStableDelayAcrossMultipleFlushCyclesWhenBatchIsEmpty() {
      // Regression test: the rescheduled flush delay must remain stable across
      // repeated flush cycles and not degrade to zero.

      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setDelay(1); // 1 second
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      // when
      for (int cycle = 0; cycle < 4; cycle++) {
        testController.runScheduledTasks(Duration.ofSeconds(2));
        clock.advance(1000);

        // then
        final var tasks = testController.getScheduledTasks();
        assertThat(tasks.getLast().getDelay()).isEqualTo(Duration.ofMillis(1000));
      }
    }

    @Test
    void shouldFlushOnExportWhenClockWasMovedBackAfterFlush() {
      // The clock API can move the exporter's clock forward and later reset it. A flush while the
      // clock is ahead records a lastFlushTimestamp in the future, which must not delay flushes
      // once the clock is back.

      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setSize(10); // a single export never triggers a size-based flush
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      clock.advance(120_000);
      exporter.export(protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(1L)));
      assertThat(testController.getPosition()).as("flushed while clock is ahead").isEqualTo(1L);

      // when
      clock.advance(-120_000);
      exporter.export(protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(2L)));

      // then
      assertThat(testController.getPosition())
          .as("record exported after the clock moved back must not wait for the clock to catch up")
          .isEqualTo(2L);
    }

    @Test
    void shouldFlushPendingRecordsOnScheduledFlushWhenClockWasMovedBackAfterFlush() {
      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setSize(10);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      // the scheduled flush runs while the clock is ahead and records a future lastFlushTimestamp
      clock.advance(120_000);
      testController.runScheduledTasks(Duration.ofSeconds(1));
      // exported right after that flush, so it stays pending in the batch
      exporter.export(protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(1L)));
      assertThat(testController.getPosition()).as("record is pending").isNotEqualTo(1L);

      // when
      clock.advance(-120_000);
      testController.runScheduledTasks(Duration.ofSeconds(2));

      // then
      assertThat(testController.getPosition()).isEqualTo(1L);
      assertThat(testController.getScheduledTasks().getLast().getDelay())
          .as("next flush is scheduled within the configured delay")
          .isLessThanOrEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void shouldNotScheduleFlushBeyondConfiguredDelayWhenClockWasMovedBack() {
      // given
      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      clock.advance(120_000);
      testController.runScheduledTasks(Duration.ofSeconds(1));

      // when
      clock.advance(-120_000);
      testController.runScheduledTasks(Duration.ofSeconds(2));

      // then
      assertThat(testController.getScheduledTasks().getLast().getDelay())
          .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void shouldRetryFailedScheduledFlushWithinConfiguredDelayWhenClockWasMovedBack() {
      // A failed flush does not update lastFlushTimestamp, so the retry is scheduled from a
      // lastFlushTimestamp that is still in the future.

      // given
      final var failingBatchRequest =
          mock(BatchRequest.class, Mockito.withSettings().defaultAnswer(Answers.RETURNS_SELF));
      Mockito.doThrow(new PersistenceException("flush failed"))
          .when(failingBatchRequest)
          .execute(Mockito.any());
      final var failingAdapter = spy(stubbedClientAdapterInUse);
      doReturn(failingBatchRequest).when(failingAdapter).createBatchRequest();
      mockedClientAdapterFactory
          .when(() -> ClientAdapter.of(configuration.getConnect()))
          .thenReturn(failingAdapter);

      final var clock = new MutableClock(1000);
      testContext.setClock(clock);
      configuration.getBulk().setSize(10);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      clock.advance(120_000);
      testController.runScheduledTasks(Duration.ofSeconds(1));
      exporter.export(protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(1L)));

      // when
      clock.advance(-120_000);
      testController.runScheduledTasks(Duration.ofSeconds(2));

      // then
      Mockito.verify(failingBatchRequest, Mockito.atLeastOnce()).execute(Mockito.any());
      assertThat(testController.getPosition()).as("flush failed").isNotEqualTo(1L);
      assertThat(testController.getScheduledTasks().getLast().getDelay())
          .as("retry backs off by the configured delay instead of retrying immediately")
          .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void shouldNotRescheduleImmediatelyWhenFlushAdvancesTheClock() {
      // The scheduled task reads the clock before flushing, and a flush stamps lastFlushTimestamp
      // after it, so the stamp can be slightly ahead of the time used to reschedule.

      // given
      final var clock = new MutableClock(1000);
      final var slowBatchRequest =
          mock(BatchRequest.class, Mockito.withSettings().defaultAnswer(Answers.RETURNS_SELF));
      Mockito.doAnswer(
              invocation -> {
                clock.advance(5);
                return null;
              })
          .when(slowBatchRequest)
          .execute(Mockito.any());
      final var slowAdapter = spy(stubbedClientAdapterInUse);
      doReturn(slowBatchRequest).when(slowAdapter).createBatchRequest();
      mockedClientAdapterFactory
          .when(() -> ClientAdapter.of(configuration.getConnect()))
          .thenReturn(slowAdapter);

      testContext.setClock(clock);
      configuration.getBulk().setSize(10);
      configuration.getBulk().setDelay(1);
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);
      exporter.export(protocolFactory.generateRecord(ValueType.VARIABLE, b -> b.withPosition(1L)));

      // when
      clock.advance(1000);
      testController.runScheduledTasks(Duration.ofSeconds(1));

      // then
      assertThat(testController.getPosition()).as("flushed by the scheduled task").isEqualTo(1L);
      assertThat(testController.getScheduledTasks().getLast().getDelay())
          .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void shouldCancelScheduledFlushTaskOnClose() {
      exporter =
          new CamundaExporter(
              targetIndexLocator,
              resourceProvider,
              new ExporterMetadata(TestObjectMapper.objectMapper()));
      exporter.configure(testContext);
      exporter.open(testController);

      final var tasks = testController.getScheduledTasks();
      final var flushTask = tasks.getLast();
      assertThat(flushTask.isCanceled()).isEqualTo(false);

      exporter.close();

      assertThat(flushTask.isCanceled()).isEqualTo(true);
    }
  }
}
