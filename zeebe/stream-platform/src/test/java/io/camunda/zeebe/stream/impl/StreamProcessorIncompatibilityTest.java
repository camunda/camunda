/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl;

import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ACTIVATE_ELEMENT;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.description;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.api.RecordProcessorContext;
import io.camunda.zeebe.stream.util.RecordToWrite;
import io.camunda.zeebe.stream.util.Records;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthIssue;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

@ExtendWith(StreamPlatformExtension.class)
final class StreamProcessorIncompatibilityTest {

  @SuppressWarnings("unused") // injected by the extension
  private StreamPlatform streamPlatform;

  @ParameterizedTest(name = "{0}, with tail: {1}")
  @CsvSource({"PROCESSING, false", "PROCESSING, true", "REPLAY, false", "REPLAY, true"})
  void shouldOpenSuccessfullyButStopBeforeReplayOnIncompatibleRecovery(
      final StreamProcessorMode mode, final boolean withTail) {
    // given
    if (withTail) {
      streamPlatform.writeBatch(
          RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(1)),
          RecordToWrite.event()
              .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
              .key(Protocol.encodePartitionId(1, 11))
              .causedBy(0));
      streamPlatform.writeBatch(
          RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(2)));
    }
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    final var failure =
        new IncompatibleStateException("incompatible test state 41", new VersionInfo(8, 12, 3));
    doThrow(failure).doNothing().when(recordProcessor).init(any());
    final var forwarded = new CopyOnWriteArrayList<IncompatibleStateException>();
    final var newerVersions = new CopyOnWriteArrayList<VersionInfo>();

    // when
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(),
            false,
            cfg ->
                cfg.streamProcessorMode(mode)
                    .onIncompatibleState(forwarded::add)
                    .onRecordFromNewerVersion(newerVersions::add));
    final var healthReportOnOpen = streamProcessor.getHealthReport();

    // then
    assertThat(healthReportOnOpen.getStatus())
        .describedAs("what a monitor registered on return from open reads")
        .isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(healthReportOnOpen.getIssue())
        .describedAs("what a monitor registered on return from open reads")
        .isNotNull()
        .extracting(HealthIssue::message)
        .isEqualTo("incompatible test state 41");
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    Awaitility.await("the incompatibility is forwarded").until(() -> !forwarded.isEmpty());
    assertThat(forwarded)
        .describedAs("the original failure, forwarded once")
        .singleElement()
        .isSameAs(failure);
    final var healthReportAfterFailure = streamProcessor.getHealthReport();
    assertThat(healthReportAfterFailure.getStatus())
        .describedAs("what a monitor registered after the failure reads")
        .isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(healthReportAfterFailure.getIssue())
        .describedAs("what a monitor registered after the failure reads")
        .isNotNull()
        .extracting(HealthIssue::message)
        .isEqualTo("incompatible test state 41");
    verify(recordProcessor, never()).replay(any());
    verify(recordProcessor, never()).process(any(), any());
    verify(streamPlatform.getMockProcessorLifecycleAware(), never()).onRecovered(any());
    assertThat(newerVersions).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(StreamProcessorMode.class)
  void shouldPassTheFirstBatchIncompatibilityThroughUnwrapped(final StreamProcessorMode mode) {
    // given
    streamPlatform.writeBatch(
        RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(1)),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 21))
            .causedBy(0),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 22))
            .causedBy(0),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 23))
            .causedBy(0));
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    final var failure =
        new IncompatibleStateException("incompatible test state 41", new VersionInfo(8, 12, 3));
    doNothing().doThrow(failure).when(recordProcessor).replay(any());
    final var forwarded = new CopyOnWriteArrayList<IncompatibleStateException>();
    final var newerVersions = new CopyOnWriteArrayList<VersionInfo>();
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(),
            false,
            cfg ->
                cfg.streamProcessorMode(mode)
                    .onIncompatibleState(forwarded::add)
                    .onRecordFromNewerVersion(newerVersions::add),
            true);
    final var failureListener = mock(FailureListener.class);
    streamProcessor.addFailureListener(failureListener);

    // when
    streamPlatform.resumeProcessing();

    // then
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    Awaitility.await("the incompatibility is forwarded").until(() -> !forwarded.isEmpty());
    assertThat(forwarded)
        .describedAs("the original failure, not wrapped, forwarded once")
        .singleElement()
        .isSameAs(failure);
    final var report = ArgumentCaptor.forClass(HealthReport.class);
    verify(failureListener, description("reported unhealthy once")).onFailure(report.capture());
    verify(failureListener, never().description("never reported dead"))
        .onUnrecoverableFailure(any());
    assertThat(report.getValue().getStatus()).isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(report.getValue().getIssue())
        .describedAs("the reported issue")
        .isNotNull()
        .extracting(HealthIssue::message)
        .isEqualTo("incompatible test state 41");
    verify(recordProcessor, times(2)).replay(any());
    verify(recordProcessor, never()).process(any(), any());
    verify(streamPlatform.getMockProcessorLifecycleAware(), never()).onRecovered(any());
    assertThat(newerVersions).isEmpty();
    final var healthReport = streamProcessor.getHealthReport();
    assertThat(healthReport.getStatus())
        .describedAs("what a monitor registered late reads")
        .isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(healthReport.getIssue())
        .describedAs("what a monitor registered late reads")
        .isNotNull()
        .extracting(HealthIssue::message)
        .isEqualTo("incompatible test state 41");
  }

  @ParameterizedTest
  @EnumSource(StreamProcessorMode.class)
  void shouldNotRetainAnOrdinaryReplayErrorInLateHealthReports(final StreamProcessorMode mode) {
    // given
    streamPlatform.writeBatch(
        RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(1)),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 31))
            .causedBy(0));
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    doThrow(new RuntimeException("ordinary replay error 42")).when(recordProcessor).replay(any());
    final var forwarded = new CopyOnWriteArrayList<IncompatibleStateException>();

    // when
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(),
            false,
            cfg -> cfg.streamProcessorMode(mode).onIncompatibleState(forwarded::add));

    // then
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    verify(recordProcessor, atLeastOnce()).replay(any());
    Awaitility.await("a late monitor reads the closed actor")
        .untilAsserted(
            () -> {
              final var healthReport = streamProcessor.getHealthReport();
              assertThat(healthReport.getStatus())
                  .describedAs("a late monitor still reads unhealthy")
                  .isEqualTo(HealthStatus.UNHEALTHY);
              assertThat(healthReport.getIssue())
                  .isNotNull()
                  .extracting(issue -> issue.message())
                  .describedAs("an ordinary replay error is not retained")
                  .isEqualTo("actor is closed");
            });
    assertThat(forwarded).describedAs("an ordinary replay error is not forwarded").isEmpty();
  }

  @ParameterizedTest
  @EnumSource(StreamProcessorMode.class)
  void shouldDiscardTheWritesOfTheBatchWithTheIncompatibility(final StreamProcessorMode mode) {
    // given
    streamPlatform.writeBatch(
        RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(1)),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 61))
            .causedBy(0),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 62))
            .causedBy(0));
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    final var key = new DbLong();
    final var value = new DbLong();
    final var state = new AtomicReference<ColumnFamily<DbLong, DbLong>>();
    doAnswer(
            invocation -> {
              final RecordProcessorContext context = invocation.getArgument(0);
              @SuppressWarnings("unchecked")
              final var zeebeDb = (ZeebeDb<ZbColumnFamilies>) context.getZeebeDb();
              state.set(
                  zeebeDb.createColumnFamily(
                      ZbColumnFamilies.DEFAULT, context.getTransactionContext(), key, value));
              return null;
            })
        .when(recordProcessor)
        .init(any());
    doAnswer(
            invocation -> {
              key.wrapLong(61);
              value.wrapLong(1);
              state.get().insert(key, value);
              return null;
            })
        .doThrow(new IncompatibleStateException("incompatible test state 62", null))
        .when(recordProcessor)
        .replay(any());

    // when
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(), false, cfg -> cfg.streamProcessorMode(mode));

    // then
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    verify(recordProcessor, times(2)).replay(any());
    key.wrapLong(61);
    assertThat(state.get().exists(key))
        .describedAs("the write of the first event, read through the same transaction context")
        .isFalse();
  }

  @ParameterizedTest
  @EnumSource(StreamProcessorMode.class)
  void shouldNotReplayALaterBatchWhenResumedWhileStopping(final StreamProcessorMode mode)
      throws InterruptedException {
    // given
    streamPlatform.writeBatch(
        RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(1)),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(1))
            .key(Protocol.encodePartitionId(1, 71))
            .causedBy(0));
    streamPlatform.writeBatch(
        RecordToWrite.command().processInstance(ACTIVATE_ELEMENT, Records.processInstance(2)),
        RecordToWrite.event()
            .processInstance(ELEMENT_ACTIVATING, Records.processInstance(2))
            .key(Protocol.encodePartitionId(1, 72))
            .causedBy(0));
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    final var failure =
        new IncompatibleStateException("incompatible test state 71", new VersionInfo(8, 12, 3));
    final var firstReplayStarted = new CountDownLatch(1);
    final var releaseFirstReplay = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              firstReplayStarted.countDown();
              releaseFirstReplay.await(10, TimeUnit.SECONDS);
              throw failure;
            })
        .doNothing()
        .when(recordProcessor)
        .replay(any());
    final var forwarded = new CopyOnWriteArrayList<IncompatibleStateException>();
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(),
            false,
            cfg -> cfg.streamProcessorMode(mode).onIncompatibleState(forwarded::add));
    assertThat(firstReplayStarted.await(10, TimeUnit.SECONDS))
        .describedAs("the first batch is being replayed")
        .isTrue();

    // when
    streamProcessor.pauseProcessing();
    streamProcessor.resumeProcessing();
    releaseFirstReplay.countDown();

    // then
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    Awaitility.await("the incompatibility is forwarded").until(() -> !forwarded.isEmpty());
    assertThat(forwarded)
        .describedAs("the original failure, forwarded once")
        .singleElement()
        .isSameAs(failure);
    verify(recordProcessor, times(1).description("the second batch is never replayed"))
        .replay(any());
  }

  @ParameterizedTest
  @EnumSource(StreamProcessorMode.class)
  void shouldRejectCallsQueuedBeforeAnIncompatibleRecovery(final StreamProcessorMode mode)
      throws InterruptedException {
    // given
    final var recordProcessor = streamPlatform.getDefaultMockedRecordProcessor();
    final var failure =
        new IncompatibleStateException("incompatible test state 81", new VersionInfo(8, 12, 3));
    final var initStarted = new CountDownLatch(1);
    final var releaseInit = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              initStarted.countDown();
              releaseInit.await(10, TimeUnit.SECONDS);
              throw failure;
            })
        .doNothing()
        .when(recordProcessor)
        .init(any());
    final var forwarded = new CopyOnWriteArrayList<IncompatibleStateException>();
    final var failureListener = mock(FailureListener.class);
    final var queuedCalls = new CopyOnWriteArrayList<ActorFuture<?>>();
    streamPlatform.onOpening(
        streamProcessor -> {
          try {
            assertThat(initStarted.await(10, TimeUnit.SECONDS))
                .describedAs("init is held")
                .isTrue();
          } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
          }
          streamProcessor.addFailureListener(failureListener);
          queuedCalls.add(streamProcessor.pauseProcessing());
          queuedCalls.add(streamProcessor.resumeProcessing());
          queuedCalls.add(streamProcessor.getLastProcessedPositionAsync());
          queuedCalls.add(streamProcessor.getLastWrittenPositionAsync());
          releaseInit.countDown();
        });

    // when
    final var streamProcessor =
        streamPlatform.buildStreamProcessor(
            streamPlatform.getLogStream(),
            false,
            cfg -> cfg.streamProcessorMode(mode).onIncompatibleState(forwarded::add));

    // then
    Awaitility.await("the stream processor stops").until(streamProcessor::isFailed);
    Awaitility.await("the incompatibility is forwarded").until(() -> !forwarded.isEmpty());
    assertThat(forwarded)
        .describedAs("the original failure, forwarded once")
        .singleElement()
        .isSameAs(failure);
    final var report = ArgumentCaptor.forClass(HealthReport.class);
    verify(failureListener, description("reported unhealthy once")).onFailure(report.capture());
    verify(failureListener, never().description("never reported dead"))
        .onUnrecoverableFailure(any());
    assertThat(report.getValue().getIssue())
        .describedAs("the reported issue")
        .isNotNull()
        .extracting(HealthIssue::message)
        .isEqualTo("incompatible test state 81");
    assertThat(queuedCalls)
        .describedAs("the queued calls are rejected")
        .allSatisfy(
            call -> assertThat(call.toCompletableFuture()).failsWithin(Duration.ofSeconds(10)));
  }
}
