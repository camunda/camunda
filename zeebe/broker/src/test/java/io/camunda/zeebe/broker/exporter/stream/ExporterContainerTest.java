/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterLoadException;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector.ExporterInitializationInfo;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.agrona.collections.MutableLong;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Execution(ExecutionMode.CONCURRENT)
final class ExporterContainerTest {

  private static final String EXPORTER_ID = "fakeExporter";
  private static final PartitionId PARTITION_ID =
      new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 123);
  private static final String REGISTERED_COUNTER_NAME = "zeebe_exporter_counter";

  private ExporterContainerRuntime runtime;
  private FakeExporter exporter;
  private ExporterContainer exporterContainer;

  @AfterEach
  void closeRuntime() {
    if (runtime != null) {
      runtime.close();
    }
  }

  public static class FakeExporter implements Exporter {

    private Context context;
    private Controller controller;
    private Record<?> record;
    private boolean closed;

    public Context getContext() {
      return context;
    }

    public Controller getController() {
      return controller;
    }

    public Record<?> getRecord() {
      return record;
    }

    public boolean isClosed() {
      return closed;
    }

    @Override
    public void configure(final Context context) throws Exception {
      this.context = context;
    }

    @Override
    public void open(final Controller controller) {
      this.controller = controller;
    }

    @Override
    public void close() {
      closed = true;
    }

    @Override
    public void export(final Record<?> record) {
      this.record = record;
    }
  }

  public static final class FakeExporterWithMetrics extends FakeExporter implements Exporter {
    @Override
    public void configure(final Context context) throws Exception {
      super.context = context;

      Counter.builder(REGISTERED_COUNTER_NAME).register(context.getMeterRegistry());
    }
  }

  private static final class AlwaysRejectingFilter implements Context.RecordFilter {

    @Override
    public boolean acceptType(final RecordType recordType) {
      return false;
    }

    @Override
    public boolean acceptValue(final ValueType valueType) {
      return false;
    }

    @Override
    public boolean acceptIntent(final Intent intent) {
      return false;
    }
  }

  private static final class ConfigurableFilter implements Context.RecordFilter {

    private final boolean acceptTypeResult;
    private final boolean acceptValueResult;
    private final boolean acceptIntentResult;
    private final boolean acceptRecordResult;

    private ConfigurableFilter(
        final boolean acceptTypeResult,
        final boolean acceptValueResult,
        final boolean acceptIntentResult,
        final boolean acceptRecordResult) {
      this.acceptTypeResult = acceptTypeResult;
      this.acceptValueResult = acceptValueResult;
      this.acceptIntentResult = acceptIntentResult;
      this.acceptRecordResult = acceptRecordResult;
    }

    static Builder builder() {
      return new Builder();
    }

    @Override
    public boolean acceptType(final RecordType recordType) {
      return acceptTypeResult;
    }

    @Override
    public boolean acceptValue(final ValueType valueType) {
      return acceptValueResult;
    }

    @Override
    public boolean acceptIntent(final Intent intent) {
      return acceptIntentResult;
    }

    @Override
    public boolean acceptRecord(final Record<?> record) {
      return acceptRecordResult;
    }

    static final class Builder {
      private boolean acceptTypeResult;
      private boolean acceptValueResult;
      private boolean acceptIntentResult;
      private boolean acceptRecordResult;

      private Builder() {
        // defaults to false for all flags
      }

      Builder acceptTypeResult(final boolean acceptTypeResult) {
        this.acceptTypeResult = acceptTypeResult;
        return this;
      }

      Builder acceptValueResult(final boolean acceptValueResult) {
        this.acceptValueResult = acceptValueResult;
        return this;
      }

      Builder acceptIntentResult(final boolean acceptIntentResult) {
        this.acceptIntentResult = acceptIntentResult;
        return this;
      }

      Builder acceptRecordResult(final boolean acceptRecordResult) {
        this.acceptRecordResult = acceptRecordResult;
        return this;
      }

      ConfigurableFilter build() {
        return new ConfigurableFilter(
            acceptTypeResult, acceptValueResult, acceptIntentResult, acceptRecordResult);
      }
    }
  }

  /**
   * Exporter that always throws {@link ExporterException} with {@link
   * ExporterException.Compensation#REOPEN} and tracks how many times {@link #open} was called.
   */
  public static final class ReopenThrowingExporter extends FakeExporter {

    private int openCount;

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      openCount++;
    }

    public int getOpenCount() {
      return openCount;
    }

    @Override
    public void export(final Record<?> record) {
      throw new ExporterException(
          "position mismatch detected", ExporterException.Compensation.REOPEN);
    }
  }

  /**
   * Exporter that throws a {@link ExporterException.Compensation#REOPEN} exception on export, and
   * requests a replay on the reopen's {@link #open}, simulating a real position-mismatch recovery
   * (e.g. the RDBMS exporter re-syncing after an async DB failover).
   */
  public static final class ReplayRequestingReopenExporter extends FakeExporter {

    private int openCount;

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      openCount++;
      if (openCount > 1) {
        controller.requestReplay(0L);
      }
    }

    public int getOpenCount() {
      return openCount;
    }

    @Override
    public void export(final Record<?> record) {
      throw new ExporterException(
          "position mismatch detected", ExporterException.Compensation.REOPEN);
    }
  }

  /**
   * Exporter that always throws a plain {@link ExporterException} (defaulting to {@link
   * ExporterException.Compensation#RETRY}) and tracks how many times {@link #open} was called.
   */
  public static final class RetryThrowingExporter extends FakeExporter {

    private int openCount;

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      openCount++;
    }

    public int getOpenCount() {
      return openCount;
    }

    @Override
    public void export(final Record<?> record) {
      throw new ExporterException("export failed");
    }
  }

  /** Acknowledges the last record on close. */
  public static final class FlushingExporter extends FakeExporter {

    @Override
    public void close() {
      super.close();
      if (getRecord() != null) {
        getController().updateLastExportedRecordPosition(getRecord().getPosition());
      }
    }
  }

  /** Saves metadata on close and captures the restored metadata on open. */
  public static final class MetadataFlushingExporter extends FakeExporter {

    private byte[] metadataOnOpen;

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      metadataOnOpen = controller.readMetadata().orElse(null);
    }

    @Override
    public void close() {
      super.close();
      if (getRecord() != null) {
        getController()
            .updateLastExportedRecordPosition(getRecord().getPosition(), "flushed".getBytes());
      }
    }
  }

  /** Exporter that can't be opened while its {@code fail} argument is set. */
  public static final class OpenReplayingExporter extends FakeExporter {

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      final var replayTo = getContext().getConfiguration().getArguments().get("replayTo");
      if (replayTo != null) {
        controller.requestReplay((Long) replayTo);
      }
    }
  }

  public static final class SchedulingExporter extends FakeExporter {

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      @SuppressWarnings("unchecked")
      final var ran = (List<Exporter>) getContext().getConfiguration().getArguments().get("ran");
      controller.scheduleCancellableTask(Duration.ofMillis(50), () -> ran.add(this));
    }
  }

  public static final class SchedulingOpenFailingExporter extends FakeExporter {

    @Override
    public void open(final Controller controller) {
      super.open(controller);
      final var arguments = getContext().getConfiguration().getArguments();
      @SuppressWarnings("unchecked")
      final var ran = (List<Exporter>) arguments.get("ran");
      controller.scheduleCancellableTask(Duration.ofMillis(50), () -> ran.add(this));
      if (((AtomicBoolean) arguments.get("fail")).get()) {
        throw new IllegalStateException("cannot connect");
      }
    }
  }

  public static final class ConstructionFailingExporter extends FakeExporter {

    static final AtomicBoolean FAIL = new AtomicBoolean();

    public ConstructionFailingExporter() {
      if (FAIL.get()) {
        throw new IllegalStateException("cannot construct");
      }
    }
  }

  public static final class OpenFailingExporter extends FakeExporter {

    @Override
    public void open(final Controller controller) {
      final var fail = (AtomicBoolean) getContext().getConfiguration().getArguments().get("fail");
      if (fail.get()) {
        throw new IllegalStateException("cannot connect");
      }
      super.open(controller);
    }
  }

  /** Exporter that can't be configured while its {@code fail} argument is set. */
  public static final class ConfigureFailingExporter extends FakeExporter {

    @Override
    public void configure(final Context context) throws Exception {
      super.configure(context);
      final var fail = (AtomicBoolean) context.getConfiguration().getArguments().get("fail");
      if (fail.get()) {
        throw new IllegalArgumentException("rejected arguments");
      }
    }
  }

  @Nested
  class WithDefaultInitialization {

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) throws ExporterLoadException {
      runtime = new ExporterContainerRuntime(storagePath);

      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, FakeExporter.class, Map.of("key", "value"));
      exporterContainer = runtime.newContainer(descriptor, PARTITION_ID);
      exporter = (FakeExporter) exporterContainer.getExporter();
    }

    @Test
    void shouldConfigureExporter() throws Exception {
      // given

      // when
      exporterContainer.configureExporter();

      // then
      assertThat(exporter.getContext()).isNotNull();
      assertThat(exporter.getContext().getLogger()).isNotNull();
      assertThat(exporter.getContext().getConfiguration()).isNotNull();
      assertThat(exporter.getContext().getConfiguration().getId()).isEqualTo(EXPORTER_ID);
      assertThat(exporter.getContext().getPartitionId()).isEqualTo(PARTITION_ID.number());
      assertThat(exporter.getContext().getConfiguration().getArguments())
          .isEqualTo(Map.of("key", "value"));
    }

    @Test
    void shouldExposeDefaultPhysicalTenantIdToExporter() throws Exception {
      // when
      exporterContainer.configureExporter();

      // then
      assertThat(exporter.getContext().getPhysicalTenantId())
          .isEqualTo(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    }

    @Test
    void shouldExposeExplicitPhysicalTenantIdToExporter() throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  "tenantExporter", FakeExporter.class, Map.of("key", "value"));
      final var container = runtime.newContainer(descriptor, new PartitionId("tenant-a", 1));
      final var tenantExporter = (FakeExporter) container.getExporter();

      // when
      container.configureExporter();

      // then
      assertThat(tenantExporter.getContext().getPhysicalTenantId()).isEqualTo("tenant-a");
    }

    @Test
    void shouldOpenExporter() throws Exception {
      // given
      exporterContainer.configureExporter();

      // when
      exporterContainer.openExporter();

      // then
      assertThat(exporter.getController()).isNotNull();
      assertThat(exporter.getController()).isEqualTo(exporterContainer);
    }

    @Test
    void shouldInitPositionToDefaultIfNotExistInState() throws Exception {
      // given
      exporterContainer.configureExporter();

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition()).isEqualTo(-1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1);
    }

    @Test
    void shouldInitPositionWithStateValues() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0xCAFE);

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition()).isEqualTo(0xCAFE);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(0xCAFE);
    }

    @Test
    void shouldNotExportWhenRecordPositionIsSmaller() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0xCAFE);
      exporterContainer.initMetadata();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
    }

    @Test
    void shouldUpdateUnacknowledgedPositionOnExport() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNotNull();
      assertThat(exporter.getRecord()).isEqualTo(mockedRecord);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldUpdateUnacknowledgedPositionMultipleTimes() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // when
      final var secondRecord = mock(TypedRecord.class);
      when(secondRecord.getPosition()).thenReturn(2L);
      exporterContainer.exportRecord(recordMetadata, secondRecord);

      // then
      assertThat(exporter.getRecord()).isNotNull();
      assertThat(exporter.getRecord()).isEqualTo(secondRecord);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(2);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldUpdateExporterPosition() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // when
      exporterContainer.updateLastExportedRecordPosition(mockedRecord.getPosition());
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(1);
    }

    @Test
    void shouldNotUpdateExporterPositionToSmallerValue() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // when
      exporterContainer.updateLastExportedRecordPosition(-1);
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(-1L);
    }

    @Test
    void shouldNotUpdateExporterPositionInDifferentOrder() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);
      when(mockedRecord.getPosition()).thenReturn(2L);
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // when
      exporterContainer.updateLastExportedRecordPosition(2);
      exporterContainer.updateLastExportedRecordPosition(1);
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(2);
      assertThat(exporterContainer.getPosition()).isEqualTo(2);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(
        value = ExporterPhase.class,
        names = {"SOFT_PAUSED", "PAUSED"})
    void shouldNotUpdateExporterPositionIfPaused(final ExporterPhase phase) throws Exception {
      // given - nothing guarantees an exporter won't call updateLastExportedRecordPosition from a
      // background task while paused, so the guard must hold regardless of what the exporter
      // itself does
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter();
      pause(phase);

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // when
      exporterContainer.updateLastExportedRecordPosition(mockedRecord.getPosition());
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }

    @ParameterizedTest
    @EnumSource(
        value = ExporterPhase.class,
        names = {"SOFT_PAUSED", "PAUSED"})
    void shouldUpdatePositionWhenResumedAfterPause(final ExporterPhase phase) throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter();
      pause(phase);

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final byte[] metadata = "metadata".getBytes();
      final var recordMetadata = new RecordMetadata().requestId(1L);
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      exporterContainer.updateLastExportedRecordPosition(mockedRecord.getPosition(), metadata);
      awaitPreviousCall();

      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
      assertThat(exporterContainer.readMetadata()).isNotPresent();

      // when
      exporterContainer.resumeExporter();
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(exporterContainer.readMetadata()).isPresent().hasValue(metadata);
    }

    private void pause(final ExporterPhase phase) {
      if (phase == ExporterPhase.SOFT_PAUSED) {
        exporterContainer.softPauseExporter();
      } else {
        exporterContainer.hardPauseExporter();
      }
    }

    @Test
    void shouldNotPersistPositionZeroOnResumeWithoutAcknowledgment() throws Exception {
      // given - a fresh exporter that never acknowledges (e.g. BlockingExporter)
      exporterContainer.configureExporter();
      exporterContainer.initMetadata();
      exporterContainer.openExporter();
      exporterContainer.softPauseExporter();

      // when
      exporterContainer.resumeExporter();
      awaitPreviousCall();

      // then - position 0 must never be persisted, see #52257. Inspect the raw stored value
      // since getPosition() normalizes 0 to VALUE_NOT_FOUND on read.
      final var rawStoredPosition = new MutableLong(Long.MIN_VALUE);
      runtime
          .getState()
          .visitExporterState(
              (id, entry) -> {
                if (EXPORTER_ID.equals(id)) {
                  rawStoredPosition.set(entry.getPosition());
                }
              });
      assertThat(rawStoredPosition.get()).isEqualTo(-1L);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldUpdatePositionsWhenRecordIsFiltered() throws Exception {
      // given
      exporterContainer.configureExporter();
      exporter.getContext().setFilter(new AlwaysRejectingFilter());
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1L);
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
    }

    @Test
    void shouldUpdatePositionsWhenRecordIsFilteredAndPositionsAreEqual() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, mockedRecord);
      exporterContainer.updateLastExportedRecordPosition(mockedRecord.getPosition());
      awaitPreviousCall();

      // when
      exporter.getContext().setFilter(new AlwaysRejectingFilter());
      when(mockedRecord.getPosition()).thenReturn(2L);
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNotNull();
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(2);
    }

    @Test
    void shouldNotUpdatePositionsWhenRecordIsFilteredAndLastEventWasUnacknowledged()
        throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      final var firstRecord = mock(TypedRecord.class);
      when(firstRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();
      exporterContainer.exportRecord(recordMetadata, firstRecord);

      // when
      final var secondRecord = mock(TypedRecord.class);
      when(secondRecord.getPosition()).thenReturn(2L);
      exporter.getContext().setFilter(new AlwaysRejectingFilter());
      exporterContainer.exportRecord(recordMetadata, secondRecord);

      // then
      assertThat(exporter.getRecord()).isNotNull();
      assertThat(exporter.getRecord()).isEqualTo(firstRecord);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldCloseExporter() throws Exception {
      // given
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();

      // when
      exporterContainer.close();

      // then
      assertThat(exporter.isClosed()).isTrue();
    }

    @Test
    void shouldReturnEmptyMetadataIfNotExistInState() throws Exception {
      // given
      exporterContainer.configureExporter();

      // when
      final var metadata = exporterContainer.readMetadata();

      // then
      assertThat(metadata).isNotPresent();
    }

    @Test
    void shouldReadMetadataFromState() throws Exception {
      // given
      exporterContainer.configureExporter();

      final var metadata = "metadata".getBytes();
      runtime.getState().setExporterState(EXPORTER_ID, 10, BufferUtil.wrapArray(metadata));

      // when
      final var readMetadata = exporterContainer.readMetadata();

      // then
      assertThat(readMetadata).isPresent().hasValue(metadata);
    }

    @Test
    void shouldStoreMetadataInState() throws Exception {
      // given
      exporterContainer.configureExporter();

      // when
      final var metadata = "metadata".getBytes();
      exporterContainer.updateLastExportedRecordPosition(10, metadata);
      awaitPreviousCall();

      // then
      final var metadataInState = runtime.getState().getExporterMetadata(EXPORTER_ID);
      assertThat(metadataInState).isNotNull().isEqualTo(BufferUtil.wrapArray(metadata));
    }

    @Test
    void shouldNotUpdateMetadataInStateIfPositionIsSmaller() throws Exception {
      // given
      exporterContainer.configureExporter();

      final var metadataBefore = "m1".getBytes();
      exporterContainer.updateLastExportedRecordPosition(20, metadataBefore);
      awaitPreviousCall();

      // when
      final var metadataUpdated = "m2".getBytes();
      exporterContainer.updateLastExportedRecordPosition(10, metadataUpdated);
      awaitPreviousCall();

      // then
      final var metadataInState = runtime.getState().getExporterMetadata(EXPORTER_ID);
      assertThat(metadataInState).isNotNull().isEqualTo(BufferUtil.wrapArray(metadataBefore));
    }

    @Test
    void shouldStoreAndReadMetadata() throws Exception {
      // given
      exporterContainer.configureExporter();

      final var metadata = "metadata".getBytes();

      // when
      exporterContainer.updateLastExportedRecordPosition(10, metadata);
      awaitPreviousCall();

      final var readMetadata = exporterContainer.readMetadata();

      // then
      assertThat(readMetadata).isPresent().hasValue(metadata);
    }

    private void awaitPreviousCall() {
      // call is enqueued in queue and will be run after the previous call
      // when we await the call we can be sure that the previous call is also done
      runtime.getActor().getActorControl().call(() -> null).join();
    }
  }

  @Nested
  class WithInitializationInfo {
    private static final String OTHER_EXPORTER_ID = "otherExporter";
    private ExporterDescriptor descriptor;

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) throws ExporterLoadException {
      runtime = new ExporterContainerRuntime(storagePath);

      descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, FakeExporter.class, Map.of("key", "value"));
    }

    @Test
    void shouldInitializeWithGivenMetadataVersion() throws Exception {
      // given
      exporterContainer =
          runtime.newContainer(descriptor, PARTITION_ID, new ExporterInitializationInfo(10, null));

      exporterContainer.configureExporter();

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition())
          .describedAs("Position is initialized")
          .isEqualTo(-1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition())
          .describedAs("LastUnacknowledgedPosition is initialized")
          .isEqualTo(-1);
      assertThat(runtime.getState().getMetadataVersion(EXPORTER_ID))
          .describedAs("MetadataVersion is initialized")
          .isEqualTo(10);
    }

    @Test
    void shouldReInitializeWithGivenMetadataVersion() throws Exception {
      // given
      runtime.getState().setExporterState(EXPORTER_ID, 5, null);
      exporterContainer =
          runtime.newContainer(descriptor, PARTITION_ID, new ExporterInitializationInfo(10, null));

      exporterContainer.configureExporter();

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition())
          .describedAs("Position is initialized")
          .isEqualTo(-1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition())
          .describedAs("LastUnacknowledgedPosition is initialized")
          .isEqualTo(-1);
      assertThat(runtime.getState().getMetadataVersion(EXPORTER_ID))
          .describedAs("MetadataVersion is initialized")
          .isEqualTo(10);
    }

    @Test
    void shouldInitializeWithGivenExporterMetadata() throws Exception {
      // given
      final var metadata = BufferUtil.wrapString("other-metadata");
      runtime.getState().setExporterState(OTHER_EXPORTER_ID, 5, metadata);
      exporterContainer =
          runtime.newContainer(
              descriptor, PARTITION_ID, new ExporterInitializationInfo(1, OTHER_EXPORTER_ID));

      exporterContainer.configureExporter();

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition())
          .describedAs("Position is initialized")
          .isEqualTo(5);
      assertThat(exporterContainer.getLastUnacknowledgedPosition())
          .describedAs("LastUnacknowledgedPosition is initialized")
          .isEqualTo(5);
      assertThat(runtime.getState().getMetadataVersion(EXPORTER_ID))
          .describedAs("MetadataVersion is initialized")
          .isEqualTo(1);
      assertThat(BufferUtil.bufferAsString(runtime.getState().getExporterMetadata(EXPORTER_ID)))
          .describedAs("Metadata is initialized from the other exporter")
          .isEqualTo("other-metadata");
    }

    @Test
    void shouldReInitializeWithGivenExporterMetadata() throws Exception {
      // given
      final var metadata = BufferUtil.wrapString("other-metadata");
      runtime.getState().setExporterState(OTHER_EXPORTER_ID, 5, metadata);
      runtime.getState().initializeExporterState(EXPORTER_ID, 1, null, 2);
      exporterContainer =
          runtime.newContainer(
              descriptor, PARTITION_ID, new ExporterInitializationInfo(3, OTHER_EXPORTER_ID));

      exporterContainer.configureExporter();

      // when
      exporterContainer.initMetadata();

      // then
      assertThat(exporterContainer.getPosition())
          .describedAs("Position is initialized")
          .isEqualTo(5);
      assertThat(exporterContainer.getLastUnacknowledgedPosition())
          .describedAs("LastUnacknowledgedPosition is initialized")
          .isEqualTo(5);
      assertThat(runtime.getState().getMetadataVersion(EXPORTER_ID))
          .describedAs("MetadataVersion is initialized")
          .isEqualTo(3);
      assertThat(BufferUtil.bufferAsString(runtime.getState().getExporterMetadata(EXPORTER_ID)))
          .describedAs("Metadata is initialized from the other exporter")
          .isEqualTo("other-metadata");
    }

    @Test
    void shouldNotOverwriteMetadataVersion() throws Exception {
      // given
      exporterContainer =
          runtime.newContainer(descriptor, PARTITION_ID, new ExporterInitializationInfo(3, null));

      exporterContainer.configureExporter();
      exporterContainer.initMetadata();

      // when
      exporterContainer.updateLastExportedRecordPosition(15);

      // then

      Awaitility.await()
          .untilAsserted(
              () ->
                  assertThat(exporterContainer.getPosition())
                      .describedAs("Position is updated")
                      .isEqualTo(15));
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(15);
      assertThat(runtime.getState().getMetadataVersion(EXPORTER_ID))
          .describedAs("MetadataVersion is not changed")
          .isEqualTo(3);
    }

    @Test
    void shouldAddMeterToMeterRegistryGivenInContext() throws Exception {
      // given
      descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  "fakeExporterWithMetrics", FakeExporterWithMetrics.class, Map.of("key", "value"));

      final var meterRegistry = new SimpleMeterRegistry();
      exporterContainer =
          runtime.newContainer(
              descriptor, PARTITION_ID, new ExporterInitializationInfo(1, null), meterRegistry);

      exporterContainer.configureExporter();
      exporterContainer.initMetadata();

      // when
      // then
      assertThat(meterRegistry.getMeters().getFirst().getId().getName())
          .isEqualTo(REGISTERED_COUNTER_NAME);
    }
  }

  @Nested
  class RequestReplay {

    private static final long INITIAL_POSITION = 10L;
    private static final long REPLAY_POSITION = 5L;

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) throws ExporterLoadException {
      runtime = new ExporterContainerRuntime(storagePath);
    }

    @Test
    void shouldRequestReplaySuccessfully() throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, FakeExporter.class, Map.of("key", "value"));
      exporterContainer =
          runtime.newContainer(
              descriptor,
              PARTITION_ID,
              new ExporterInitializationInfo(0, null),
              new SimpleMeterRegistry(),
              pos -> true);
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, INITIAL_POSITION);
      exporterContainer.initMetadata();

      // when
      final boolean result = exporterContainer.requestReplay(REPLAY_POSITION);

      // then
      assertThat(result).isTrue();
      assertThat(exporterContainer.getPosition()).isEqualTo(REPLAY_POSITION);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(REPLAY_POSITION);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(REPLAY_POSITION);
    }

    @Test
    void shouldNotUpdateStateWhenReplayRequestIsRejected() throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, FakeExporter.class, Map.of("key", "value"));
      exporterContainer =
          runtime.newContainer(
              descriptor,
              PARTITION_ID,
              new ExporterInitializationInfo(0, null),
              new SimpleMeterRegistry(),
              pos -> false);
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, INITIAL_POSITION);
      exporterContainer.initMetadata();

      // when
      final boolean result = exporterContainer.requestReplay(REPLAY_POSITION);

      // then
      assertThat(result).isFalse();
      assertThat(exporterContainer.getPosition()).isEqualTo(INITIAL_POSITION);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(INITIAL_POSITION);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(INITIAL_POSITION);
    }
  }

  @Nested
  class RecordFilterConditions {

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) throws Exception {
      runtime = new ExporterContainerRuntime(storagePath);

      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, FakeExporter.class, Map.of("key", "value"));
      exporterContainer = runtime.newContainer(descriptor, PARTITION_ID);
      exporter = (FakeExporter) exporterContainer.getExporter();

      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
    }

    @Test
    void shouldNotExportRecordWhenTypeIsRejectedByFilter() throws Exception {
      // given
      exporter
          .getContext()
          .setFilter(
              ConfigurableFilter.builder()
                  .acceptTypeResult(false)
                  .acceptValueResult(true)
                  .acceptIntentResult(true)
                  .acceptRecordResult(true)
                  .build());

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
      // filtered record still advances committed position
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldNotExportRecordWhenValueTypeIsRejectedByFilter() throws Exception {
      // given
      exporter
          .getContext()
          .setFilter(
              ConfigurableFilter.builder()
                  .acceptTypeResult(true)
                  .acceptValueResult(false)
                  .acceptIntentResult(true)
                  .acceptRecordResult(true)
                  .build());

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldNotExportRecordWhenIntentIsRejectedByFilter() throws Exception {
      // given
      exporter
          .getContext()
          .setFilter(
              ConfigurableFilter.builder()
                  .acceptTypeResult(true)
                  .acceptValueResult(true)
                  .acceptIntentResult(false)
                  .acceptRecordResult(true)
                  .build());

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldNotExportRecordWhenRecordPredicateIsRejectedByFilter() throws Exception {
      // given
      exporter
          .getContext()
          .setFilter(
              ConfigurableFilter.builder()
                  .acceptTypeResult(true)
                  .acceptValueResult(true)
                  .acceptIntentResult(true)
                  .acceptRecordResult(false)
                  .build());

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNull();
      assertThat(exporterContainer.getPosition()).isEqualTo(1);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(-1L);
    }

    @Test
    void shouldExportRecordWhenAllFilterConditionsAccept() throws Exception {
      // given
      exporter
          .getContext()
          .setFilter(
              ConfigurableFilter.builder()
                  .acceptTypeResult(true)
                  .acceptValueResult(true)
                  .acceptIntentResult(true)
                  .acceptRecordResult(true)
                  .build());

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then
      assertThat(exporter.getRecord()).isNotNull().isEqualTo(mockedRecord);
      assertThat(exporterContainer.getLastUnacknowledgedPosition()).isEqualTo(1);
      // committed position is still previous value until record is acknowledged
      assertThat(exporterContainer.getPosition()).isEqualTo(-1L);
    }
  }

  @Nested
  class ExporterExceptionHandling {

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) {
      runtime = new ExporterContainerRuntime(storagePath);
    }

    @Test
    void shouldReopenExporterWhenExporterExceptionWithReopenCompensationIsThrown()
        throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, ReopenThrowingExporter.class, Map.of());
      exporterContainer = runtime.newContainer(descriptor, PARTITION_ID);
      final var throwingExporter = (ReopenThrowingExporter) exporterContainer.getExporter();

      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter(); // first open: openCount = 1

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      final ExportOutcome outcome = exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then — the REOPEN compensation triggers close() + openExporter() inside exportRecord();
      // since the reopen did not request a replay, the record is retried, not abandoned
      assertThat(outcome).isEqualTo(ExportOutcome.RETRY);
      assertThat(throwingExporter.isClosed())
          .describedAs("exporter was closed as part of reopen")
          .isTrue();
      assertThat(throwingExporter.getOpenCount())
          .describedAs("exporter was opened twice: once on startup, once on reopen")
          .isEqualTo(2);
    }

    @Test
    void shouldAbortRecordWhenReopenAcceptsMidRunReplayRequest() throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(
                  EXPORTER_ID, ReplayRequestingReopenExporter.class, Map.of());
      exporterContainer =
          runtime.newContainer(
              descriptor,
              PARTITION_ID,
              new ExporterInitializationInfo(0, null),
              new SimpleMeterRegistry(),
              pos -> true);
      final var throwingExporter = (ReplayRequestingReopenExporter) exporterContainer.getExporter();

      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter(); // first open: openCount = 1

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      final ExportOutcome outcome = exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then — reopen accepted a replay, so the current record is abandoned rather than retried,
      // letting the rewound log reader redeliver it (and anything missed before it) in order
      assertThat(outcome).isEqualTo(ExportOutcome.ABORT_REPLAY);
      assertThat(throwingExporter.getOpenCount())
          .describedAs("exporter was opened twice: once on startup, once on reopen")
          .isEqualTo(2);
    }

    @Test
    void shouldNotReopenExporterWhenExporterExceptionWithRetryCompensationIsThrown()
        throws Exception {
      // given
      final var descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(EXPORTER_ID, RetryThrowingExporter.class, Map.of());
      exporterContainer = runtime.newContainer(descriptor, PARTITION_ID);
      final var throwingExporter = (RetryThrowingExporter) exporterContainer.getExporter();

      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
      exporterContainer.openExporter(); // first open: openCount = 1

      final var mockedRecord = mock(TypedRecord.class);
      when(mockedRecord.getPosition()).thenReturn(1L);
      final var recordMetadata = new RecordMetadata();

      // when
      final ExportOutcome outcome = exporterContainer.exportRecord(recordMetadata, mockedRecord);

      // then — the RETRY compensation only logs the error; no close/reopen occurs
      assertThat(outcome).isEqualTo(ExportOutcome.RETRY);
      assertThat(throwingExporter.isClosed())
          .describedAs("exporter was not closed for a RETRY compensation")
          .isFalse();
      assertThat(throwingExporter.getOpenCount())
          .describedAs("exporter was opened exactly once (no reopen)")
          .isEqualTo(1);
    }
  }

  @Nested
  class Restart {

    private final List<Long> replays = new CopyOnWriteArrayList<>();
    private final AtomicBoolean rejectReplays = new AtomicBoolean();
    private ExporterDescriptor descriptor;

    @BeforeEach
    void beforeEach(final @TempDir Path storagePath) {
      runtime = new ExporterContainerRuntime(storagePath);
    }

    @Test
    void shouldBuildTheNewExporterWithTheNewArguments() throws Exception {
      // given
      start(FakeExporter.class, Map.of("key", "value"));
      exporterContainer.openExporter();
      final var current = (FakeExporter) exporterContainer.getExporter();

      // when
      restart(descriptor.withArguments(Map.of("key", "new")));

      // then
      final var restarted = (FakeExporter) exporterContainer.getExporter();
      assertThat(restarted).isNotSameAs(current);
      assertThat(current.isClosed()).isTrue();
      assertThat(restarted.getContext().getConfiguration().getArguments())
          .isEqualTo(Map.of("key", "new"));
      assertThat(restarted.getController()).isNotNull();
    }

    @Test
    void shouldKeepThePosition() throws Exception {
      // given
      start(FakeExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);
      exporterContainer.updateLastExportedRecordPosition(1L);
      awaitPreviousCall();

      // when
      restart(descriptor.withArguments(Map.of()));
      export(1L);
      final var record = export(2L);

      // then
      assertThat(exporterContainer.getPosition()).isEqualTo(1L);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(1L);
      assertThat(replays).isEmpty();
      assertThat(((FakeExporter) exporterContainer.getExporter()).getRecord()).isSameAs(record);
    }

    @Test
    void shouldTakeThePositionThatTheClosedExporterAcknowledges() throws Exception {
      // given
      start(FlushingExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);

      // when
      restart(descriptor.withArguments(Map.of()));
      awaitPreviousCall();

      // then
      assertThat(exporterContainer.getPosition()).isEqualTo(1L);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(1L);
    }

    @Test
    void shouldReplayTheRecordsThatTheClosedExporterDidNotAcknowledge() throws Exception {
      // given
      start(FakeExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);
      final var acknowledged = exporterContainer.getPosition();

      // when
      restart(descriptor.withArguments(Map.of()));
      final var record = export(1L);

      // then
      assertThat(replays).containsExactly(acknowledged);
      assertThat(((FakeExporter) exporterContainer.getExporter()).getRecord()).isSameAs(record);
    }

    @Test
    void shouldNotOpenTheNewExporterIfTheCurrentOneWasNotOpen() throws Exception {
      // given
      start(FakeExporter.class, Map.of());

      // when
      restart(descriptor.withArguments(Map.of("key", "new")));

      // then
      final var restarted = (FakeExporter) exporterContainer.getExporter();
      assertThat(restarted.getContext().getConfiguration().getArguments())
          .isEqualTo(Map.of("key", "new"));
      assertThat(restarted.getController()).isNull();
    }

    @Test
    void shouldOpenTheReplacementWhenOpenIsRequestedDuringRestart() throws Exception {
      // given
      start(FakeExporter.class, Map.of());
      final var original = (FakeExporter) exporterContainer.getExporter();

      // when
      onActor(
          () -> {
            exporterContainer.restart(descriptor.withArguments(Map.of("key", "new")), () -> {});
            exporterContainer.openExporter();
            return null;
          });
      awaitPreviousCall();

      // then
      assertThat(original.getController()).isNull();
      final var replacement = (FakeExporter) exporterContainer.getExporter();
      assertThat(replacement.getController()).isSameAs(exporterContainer);
    }

    @Test
    void shouldHoldBackRecordsUntilTheNewExporterCanBeConfigured() throws Exception {
      // given
      start(ConfigureFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));

      // when
      final var heldBack = onActor(() -> exportOutcome(1L));
      fail.set(false);
      final var exported = onActor(() -> exportOutcome(1L));

      // then
      assertThat(heldBack).isEqualTo(ExportOutcome.RETRY);
      assertThat(exported).isEqualTo(ExportOutcome.EXPORTED);
      final var restarted = (FakeExporter) exporterContainer.getExporter();
      assertThat(restarted.getRecord().getPosition()).isEqualTo(1L);
      assertThat(restarted.getController()).isNotNull();
    }

    @Test
    void shouldOpenTheNewExporterWithWhatTheClosedExporterAcknowledged() throws Exception {
      // given
      start(MetadataFlushingExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);

      // when
      restart(descriptor.withArguments(Map.of("key", "new")));

      // then
      final var restarted = (MetadataFlushingExporter) exporterContainer.getExporter();
      assertThat(restarted.metadataOnOpen).isEqualTo("flushed".getBytes());
      assertThat(exporterContainer.getPosition()).isEqualTo(1L);
      assertThat(replays).isEmpty();
    }

    @Test
    void shouldAbandonTheRecordWhenTheRestartReplaysEarlierOnes() throws Exception {
      // given
      start(FakeExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);
      final var acknowledged = exporterContainer.getPosition();
      rejectReplays.set(true);
      restart(descriptor.withArguments(Map.of("key", "new")));

      // when
      final var heldBack = onActor(() -> exportOutcome(2L));
      final var outcome =
          onActor(
              () -> {
                rejectReplays.set(false);
                return exportOutcome(2L);
              });

      // then
      assertThat(heldBack).isEqualTo(ExportOutcome.RETRY);
      assertThat(outcome).isEqualTo(ExportOutcome.ABORT_REPLAY);
      assertThat(replays).containsExactly(acknowledged);
      assertThat(((FakeExporter) exporterContainer.getExporter()).getRecord()).isNull();
    }

    @Test
    void shouldReplayTheRecordsSkippedWhileTheRestartIsPending() throws Exception {
      // given
      start(ConfigureFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      final var acknowledged = exporterContainer.getPosition();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));

      // when
      onActor(
          () -> {
            exporterContainer.updatePositionOnSkipIfUpToDate(5L);
            return null;
          });
      final var outcome =
          onActor(
              () -> {
                fail.set(false);
                return exportOutcome(6L);
              });

      // then
      assertThat(outcome).isEqualTo(ExportOutcome.ABORT_REPLAY);
      assertThat(replays).containsExactly(acknowledged);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(acknowledged);
    }

    @Test
    void shouldRetryTheRestartWhenTheNewExporterCannotBeOpened() throws Exception {
      // given
      start(OpenFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));

      // when
      final var heldBack = onActor(() -> exportOutcome(1L));
      fail.set(false);

      // then
      assertThat(heldBack).isEqualTo(ExportOutcome.RETRY);
      Awaitility.await("the restart is retried in the background")
          .untilAsserted(
              () ->
                  assertThat(
                          onActor(
                              () ->
                                  ((FakeExporter) exporterContainer.getExporter()).getController()))
                      .isNotNull());
      final var restarted = (FakeExporter) exporterContainer.getExporter();
      assertThat(restarted.isClosed()).isFalse();
      assertThat(onActor(() -> exportOutcome(1L))).isEqualTo(ExportOutcome.EXPORTED);
      assertThat(restarted.getRecord().getPosition()).isEqualTo(1L);
    }

    @Test
    void shouldReplayOnlyOnceTheNewExporterIsOpen() throws Exception {
      // given
      start(OpenFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      export(1L);
      final var acknowledged = exporterContainer.getPosition();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));

      // when
      final var heldBack =
          onActor(
              () -> {
                final var first = exportOutcome(2L);
                exporterContainer.updatePositionOnSkipIfUpToDate(2L);
                final var second = exportOutcome(3L);
                return List.of(first, second);
              });
      final var replaysWhileFailing = List.copyOf(replays);
      final var outcome =
          onActor(
              () -> {
                fail.set(false);
                return exportOutcome(3L);
              });

      // then
      assertThat(heldBack).containsOnly(ExportOutcome.RETRY);
      assertThat(replaysWhileFailing).isEmpty();
      assertThat(outcome).isEqualTo(ExportOutcome.ABORT_REPLAY);
      assertThat(replays).containsExactly(acknowledged);
    }

    @Test
    void shouldLeaveTheReplayToTheNewExporterWhenItRequestsOne() throws Exception {
      // given
      start(OpenReplayingExporter.class, Map.of());
      exporterContainer.openExporter();
      export(1L);
      final var requested = exporterContainer.getPosition() - 1;

      // when
      restart(descriptor.withArguments(Map.of("replayTo", requested)));

      // then
      assertThat(replays).containsExactly(requested);
      assertThat(exporterContainer.getPosition()).isEqualTo(requested);
    }

    @Test
    void shouldNotRunTheTasksThatTheRestartedExporterScheduled() throws Exception {
      // given
      final var ran = new CopyOnWriteArrayList<Exporter>();
      start(SchedulingExporter.class, Map.of("ran", ran));
      final var current = exporterContainer.getExporter();

      // when
      onActor(
          () -> {
            // Use one job so the scheduled task can't run before the restart.
            exporterContainer.openExporter();
            exporterContainer.restart(descriptor.withArguments(Map.of("ran", ran)), () -> {});
            return null;
          });
      awaitPreviousCall();

      // then
      final var restarted = exporterContainer.getExporter();
      Awaitility.await("the new exporter's task runs").until(() -> ran.contains(restarted));
      assertThat(ran).doesNotContain(current);
    }

    @Test
    void shouldNotRunTheTasksOfAnExporterThatFailedToOpen() throws Exception {
      // given
      final var ran = new CopyOnWriteArrayList<Exporter>();
      final var fail = new AtomicBoolean(true);
      start(SchedulingOpenFailingExporter.class, Map.of("ran", ran, "fail", new AtomicBoolean()));
      onActor(
          () -> {
            exporterContainer.openExporter();
            exporterContainer.restart(
                descriptor.withArguments(Map.of("ran", ran, "fail", fail)), () -> {});
            return null;
          });
      awaitPreviousCall();
      final var failed = exporterContainer.getExporter();

      // when
      final var outcome =
          onActor(
              () -> {
                fail.set(false);
                return exportOutcome(1L);
              });

      // then
      assertThat(outcome).isEqualTo(ExportOutcome.EXPORTED);
      final var restarted = exporterContainer.getExporter();
      assertThat(restarted).isNotSameAs(failed);
      Awaitility.await("the new exporter's task runs").until(() -> ran.contains(restarted));
      assertThat(ran).doesNotContain(failed);
    }

    @Test
    void shouldKeepThePositionForTheReplayThatTheRestartStillOwes() throws Exception {
      // given
      start(ConfigureFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      final var acknowledged = exporterContainer.getPosition();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));
      onActor(
          () -> {
            exporterContainer.updatePositionOnSkipIfUpToDate(5L);
            rejectReplays.set(true);
            fail.set(false);
            return exportOutcome(6L);
          });

      // when
      onActor(
          () -> {
            exporterContainer.updatePositionOnSkipIfUpToDate(7L);
            return null;
          });
      final var outcome =
          onActor(
              () -> {
                rejectReplays.set(false);
                return exportOutcome(8L);
              });

      // then
      assertThat(outcome).isEqualTo(ExportOutcome.ABORT_REPLAY);
      assertThat(replays).containsExactly(acknowledged);
      assertThat(runtime.getState().getPosition(EXPORTER_ID)).isEqualTo(acknowledged);
    }

    @Test
    void shouldNotReplayTheRecordsThatTheExporterAlreadyHas() throws Exception {
      // given
      start(ConfigureFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      export(1L);
      exporterContainer.updateLastExportedRecordPosition(1L);
      awaitPreviousCall();
      final var fail = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", fail)));

      // when
      onActor(
          () -> {
            exporterContainer.updatePositionOnSkipIfUpToDate(1L);
            return null;
          });
      final var outcome =
          onActor(
              () -> {
                fail.set(false);
                return exportOutcome(2L);
              });

      // then
      assertThat(outcome).isEqualTo(ExportOutcome.EXPORTED);
      assertThat(replays).isEmpty();
    }

    @Test
    void shouldRetryARestartThatFailsAfterAnEarlierOneWasRetried() throws Exception {
      // given
      start(OpenFailingExporter.class, Map.of("fail", new AtomicBoolean()));
      exporterContainer.openExporter();
      final var first = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", first)));
      first.set(false);
      awaitOpened(first);

      // when
      final var second = new AtomicBoolean(true);
      restart(descriptor.withArguments(Map.of("fail", second)));
      second.set(false);

      // then
      awaitOpened(second);
    }

    @Test
    void shouldHoldBackRecordsUntilTheNewExporterCanBeBuilt() throws Exception {
      // given
      start(ConstructionFailingExporter.class, Map.of());
      exporterContainer.openExporter();
      final var current = exporterContainer.getExporter();
      ConstructionFailingExporter.FAIL.set(true);
      try {
        restart(descriptor.withArguments(Map.of("key", "new")));

        // when
        final var heldBack = onActor(() -> exportOutcome(1L));
        final var exported =
            onActor(
                () -> {
                  ConstructionFailingExporter.FAIL.set(false);
                  return exportOutcome(1L);
                });

        // then
        assertThat(heldBack).isEqualTo(ExportOutcome.RETRY);
        assertThat(exported).isEqualTo(ExportOutcome.EXPORTED);
        final var restarted = (FakeExporter) exporterContainer.getExporter();
        assertThat(restarted).isNotSameAs(current);
        assertThat(restarted.getRecord().getPosition()).isEqualTo(1L);
      } finally {
        ConstructionFailingExporter.FAIL.set(false);
      }
    }

    @Test
    void shouldStartOnlyTheLatestOfTwoRestartsRequestedTogether() throws Exception {
      // given
      start(FakeExporter.class, Map.of("key", "value"));
      exporterContainer.openExporter();
      export(1L);
      final var acknowledged = exporterContainer.getPosition();
      final var current = (FakeExporter) exporterContainer.getExporter();
      final var onRestarted = new CopyOnWriteArrayList<String>();

      // when
      onActor(
          () -> {
            exporterContainer.restart(
                descriptor.withArguments(Map.of("key", "first")), () -> onRestarted.add("first"));
            exporterContainer.restart(
                descriptor.withArguments(Map.of("key", "second")), () -> onRestarted.add("second"));
            return null;
          });
      awaitPreviousCall();

      // then
      final var restarted = (FakeExporter) exporterContainer.getExporter();
      assertThat(current.isClosed()).isTrue();
      assertThat(restarted.getContext().getConfiguration().getArguments())
          .isEqualTo(Map.of("key", "second"));
      assertThat(restarted.getController()).isNotNull();
      assertThat(onRestarted).containsExactly("second");
      assertThat(replays).containsExactly(acknowledged);
    }

    private void start(
        final Class<? extends Exporter> exporterClass, final Map<String, Object> args)
        throws Exception {
      descriptor =
          runtime
              .getRepository()
              .validateAndAddExporterDescriptor(EXPORTER_ID, exporterClass, args);
      exporterContainer =
          runtime.newContainer(
              descriptor,
              PARTITION_ID,
              new ExporterInitializationInfo(0, null),
              new SimpleMeterRegistry(),
              position -> !rejectReplays.get() && replays.add(position));
      exporterContainer.configureExporter();
      runtime.getState().setPosition(EXPORTER_ID, 0);
      exporterContainer.initMetadata();
    }

    private void awaitOpened(final AtomicBoolean fail) {
      Awaitility.await("the restart is retried in the background")
          .untilAsserted(
              () ->
                  assertThat(
                          onActor(
                              () -> {
                                final var exporter = (FakeExporter) exporterContainer.getExporter();
                                return exporter.getController() != null
                                    && exporter
                                            .getContext()
                                            .getConfiguration()
                                            .getArguments()
                                            .get("fail")
                                        == fail;
                              }))
                      .isTrue());
    }

    private void restart(final ExporterDescriptor newDescriptor) {
      onActor(
          () -> {
            exporterContainer.restart(newDescriptor, () -> {});
            return null;
          });
      // the new exporter is built in a job queued after the restart
      awaitPreviousCall();
    }

    private TypedRecord<?> export(final long position) {
      final var record = mock(TypedRecord.class);
      when(record.getPosition()).thenReturn(position);
      exporterContainer.exportRecord(new RecordMetadata(), record);
      return record;
    }

    private ExportOutcome exportOutcome(final long position) {
      final var record = mock(TypedRecord.class);
      when(record.getPosition()).thenReturn(position);
      return exporterContainer.exportRecord(new RecordMetadata(), record);
    }

    private <T> T onActor(final Callable<T> callable) {
      return runtime.getActor().getActorControl().call(callable).join();
    }

    private void awaitPreviousCall() {
      onActor(() -> null);
    }
  }
}
