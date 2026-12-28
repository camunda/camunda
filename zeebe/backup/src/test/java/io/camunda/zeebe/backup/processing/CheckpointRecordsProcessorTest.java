/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.processing.MockProcessingResult.Event;
import io.camunda.zeebe.backup.processing.MockProcessingResult.MockProcessingResultBuilder;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.stream.api.PostCommitTask;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.api.scheduling.ProcessingScheduleService;
import io.camunda.zeebe.stream.impl.RecordProcessorContextImpl;
import io.camunda.zeebe.stream.impl.state.DbKeyGenerator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class CheckpointRecordsProcessorTest {

  @TempDir Path database;
  final BackupManager backupManager = mock(BackupManager.class);
  private final BackupFormatGate formatGate = mock(BackupFormatGate.class);
  private final ProcessingScheduleService executor = mock(ProcessingScheduleService.class);

  private CheckpointRecordsProcessor processor;
  private MeterRegistry meterRegistry;
  private ProcessingResultBuilder resultBuilder;
  // Used for verifying state in the tests
  private CheckpointState state;
  private DbCheckpointMetadataState checkpointMetadataState;
  private DbBackupRangeState backupRangeState;
  private ZeebeDb zeebedb;
  private final AtomicBoolean scalingInProgress = new AtomicBoolean(false);
  private final AtomicInteger dynamicPartitionCount =
      new AtomicInteger(3); // Default partition count for tests

  @BeforeEach
  void setup() {
    zeebedb =
        new ZeebeRocksDbFactory<>(
                new RocksDbConfiguration(),
                new ConsistencyChecksSettings(true, true),
                new AccessMetricsConfiguration(Kind.NONE),
                SimpleMeterRegistry::new)
            .createDb(database.toFile());
    final RecordProcessorContextImpl context = createContext(executor, zeebedb);

    resultBuilder = new MockProcessingResultBuilder();
    meterRegistry = context.getMeterRegistry();
    processor =
        new CheckpointRecordsProcessor(
            backupManager, meterRegistry, true, UploadProgress.empty(), false, formatGate);

    processor.setScalingInProgressSupplier(scalingInProgress::get);
    processor.setPartitionCountSupplier(() -> (int) dynamicPartitionCount.get());
    processor.init(context);

    state = new DbCheckpointState(zeebedb, zeebedb.createContext());
    checkpointMetadataState = new DbCheckpointMetadataState(zeebedb, zeebedb.createContext());
    backupRangeState = new DbBackupRangeState(zeebedb, zeebedb.createContext());
  }

  private static void givenLatestBackupWithRange(
      final CheckpointState checkpointState,
      final DbBackupRangeState ranges,
      final long backupId,
      final long backupPosition) {
    checkpointState.setLatestBackupInfo(
        backupId, backupPosition, Instant.now().toEpochMilli(), CheckpointType.MANUAL_BACKUP, -1L);
    ranges.startNewRange(backupId);
  }

  private static CheckpointRecord confirmBackupCommand(
      final long checkpointId, final long checkpointPosition, final long firstLogPosition) {
    return new CheckpointRecord()
        .setCheckpointId(checkpointId)
        .setCheckpointPosition(checkpointPosition)
        .setCheckpointType(CheckpointType.MANUAL_BACKUP)
        .setFirstLogPosition(firstLogPosition);
  }

  private Event confirmedBackupEvent() {
    final var records = ((MockProcessingResult) resultBuilder.build()).records();
    assertThat(records)
        .extracting(Event::intent)
        .containsExactly(CheckpointIntent.CONFIRMED_BACKUP);
    return records.getFirst();
  }

  private RecordProcessorContextImpl createContext(
      final ProcessingScheduleService executor, final ZeebeDb zeebeDb) {
    final var context = zeebeDb.createContext();
    return new RecordProcessorContextImpl(
        1,
        executor,
        zeebeDb,
        context,
        null,
        new DbKeyGenerator(1, zeebeDb, context),
        StreamClock.controllable(InstantSource.system()),
        new SimpleMeterRegistry());
  }

  @AfterEach
  void after() throws Exception {
    zeebedb.close();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldCreateCheckpointOnCreateRecord(final boolean supportsTimestamp) {
    // given
    when(formatGate.allReplicasSupport811Records()).thenReturn(supportsTimestamp);
    final long checkpointId = 1;
    final long checkpointPosition = 10;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);
    final var backupDescriptor = BackupDescriptorImpl.from(record, -1, dynamicPartitionCount.get());

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then

    // backup is triggered with dynamic partition count
    verify(backupManager, times(1)).takeBackup(eq(checkpointId), eq(backupDescriptor));

    // followup event is written
    assertThat(result.records()).hasSize(1);
    final Event followupEvent = result.records().get(0);
    assertThat(followupEvent.intent()).isEqualTo(CheckpointIntent.CREATED);
    assertThat(followupEvent.type()).isEqualTo(RecordType.EVENT);
    assertThat(followupEvent.value()).isNotNull();

    final CheckpointRecord followupRecord = (CheckpointRecord) followupEvent.value();
    assertThat(followupRecord.getCheckpointId()).isEqualTo(checkpointId);
    assertThat(followupRecord.getCheckpointPosition()).isEqualTo(checkpointPosition);
    assertThat(followupRecord.getCheckpointTimestamp())
        .isEqualTo(supportsTimestamp ? backupDescriptor.checkpointTimestamp().toEpochMilli() : -1L);

    // state is updated
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
  }

  @Test
  void shouldNotCreateCheckpointIfAlreadyExists() {
    // given
    final long checkpointId = 1;
    final long checkpointPosition = 10;
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, Instant.now().toEpochMilli(), CheckpointType.MARKER);

    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 10, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);
    final var backupDescriptor = BackupDescriptorImpl.from(record, -1, dynamicPartitionCount.get());

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then

    // backup is not triggered
    verify(backupManager, never()).takeBackup(eq(checkpointId), eq(backupDescriptor));

    // followup event is written
    assertThat(result.records()).hasSize(1);
    final Event followupEvent = result.records().get(0);
    assertThat(followupEvent.intent()).isEqualTo(CheckpointIntent.IGNORED);
    assertThat(followupEvent.type()).isEqualTo(RecordType.EVENT);

    // state not changed
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
  }

  @Test
  void shouldNotCreateCheckpointIfHigherCheckpointExists() {
    // given
    final long checkpointId = 10;
    final long checkpointPosition = 10;
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, Instant.now().toEpochMilli(), CheckpointType.MARKER);

    final int lowerCheckpointId = 1;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(lowerCheckpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 10, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);
    final var backupDescriptor = BackupDescriptorImpl.from(record, -1, dynamicPartitionCount.get());

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then

    // backup is not triggered
    verify(backupManager, never()).takeBackup(eq(checkpointId), eq(backupDescriptor));

    // followup event is written
    assertThat(result.records()).hasSize(1);
    final Event followupEvent = result.records().get(0);
    assertThat(followupEvent.intent()).isEqualTo(CheckpointIntent.IGNORED);
    assertThat(followupEvent.type()).isEqualTo(RecordType.EVENT);

    // followup event contains latest checkpoint info
    final CheckpointRecord followupRecord = (CheckpointRecord) followupEvent.value();
    assertThat(followupRecord.getCheckpointId()).isEqualTo(checkpointId);
    assertThat(followupRecord.getCheckpointPosition()).isEqualTo(checkpointPosition);

    // state not changed
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
  }

  @Test
  void shouldReplayCreatedRecord() {
    // given
    final long checkpointId = 1;
    final long checkpointPosition = 10;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointType(CheckpointType.MARKER);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 1,
            checkpointPosition,
            CheckpointIntent.CREATED,
            RecordType.EVENT,
            value);

    // when
    processor.replay(record);

    // then
    // state is updated
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
    assertThat(state.getLatestCheckpointTimestamp()).isEqualTo(record.getTimestamp());
    assertThat(state.getLatestCheckpointType()).isEqualTo(CheckpointType.MARKER);
  }

  @Test
  void shouldRecordThePartitionCountOfACreatedMarker() {
    // given
    dynamicPartitionCount.set(5);
    final var record =
        new MockTypedCheckpointRecord(
            10,
            0,
            CheckpointIntent.CREATE,
            RecordType.COMMAND,
            new CheckpointRecord().setCheckpointId(1).setCheckpointType(CheckpointType.MARKER));

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then - the event and the stored marker name the partitions the marker was taken with
    final var created = (CheckpointRecord) result.records().getFirst().value();
    assertThat(created.getNumberOfPartitions()).isEqualTo(5);
    assertThat(checkpointMetadataState.findCheckpoint(1))
        .hasValueSatisfying(marker -> assertThat(marker.numberOfPartitions()).isEqualTo(5));
  }

  @Test
  void shouldNotRecordAPartitionCountForAMarkerCreatedWhileScaling() {
    // given
    scalingInProgress.set(true);
    dynamicPartitionCount.set(5);
    final var record =
        new MockTypedCheckpointRecord(
            10,
            0,
            CheckpointIntent.CREATE,
            RecordType.COMMAND,
            new CheckpointRecord().setCheckpointId(1).setCheckpointType(CheckpointType.MARKER));

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then - the partitions are not settled while scaling, so no restore trusts the marker
    final var created = (CheckpointRecord) result.records().getFirst().value();
    assertThat(created.getNumberOfPartitions())
        .isEqualTo(CheckpointRecord.UNKNOWN_NUMBER_OF_PARTITIONS);
    assertThat(checkpointMetadataState.findCheckpoint(1))
        .hasValueSatisfying(
            marker ->
                assertThat(marker.numberOfPartitions())
                    .isEqualTo(CheckpointRecord.UNKNOWN_NUMBER_OF_PARTITIONS));
  }

  @Test
  void shouldReplayThePartitionCountOfACreatedMarker() {
    // given
    final var value =
        new CheckpointRecord()
            .setCheckpointId(1)
            .setCheckpointPosition(10)
            .setCheckpointType(CheckpointType.MARKER)
            .setNumberOfPartitions(4);
    final var record =
        new MockTypedCheckpointRecord(11, 10, CheckpointIntent.CREATED, RecordType.EVENT, value);

    // when
    processor.replay(record);

    // then
    assertThat(checkpointMetadataState.findCheckpoint(1))
        .hasValueSatisfying(marker -> assertThat(marker.numberOfPartitions()).isEqualTo(4));
  }

  @Test
  void shouldReplayIgnoredRecord() {
    // given
    final long checkpointId = 2;
    final long checkpointPosition = 10;
    final long timestamp = Instant.now().toEpochMilli();
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, timestamp, CheckpointType.MARKER);
    final CheckpointRecord value = new CheckpointRecord().setCheckpointId(1);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(21, 20, CheckpointIntent.IGNORED, RecordType.EVENT, value);

    // when
    processor.replay(record);

    // then
    // state is not changed
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
    assertThat(state.getLatestCheckpointTimestamp()).isEqualTo(timestamp);
    assertThat(state.getLatestCheckpointType()).isEqualTo(CheckpointType.MARKER);
  }

  @Test
  void shouldNotifyListenerWhenNewCheckpointCreated() {
    // given
    final AtomicLong checkpoint = new AtomicLong();
    final AtomicReference<CheckpointType> checkpointType = new AtomicReference<>();
    processor.addCheckpointListener(
        (checkpointId, type) -> {
          checkpoint.set(checkpointId);
          checkpointType.set(type);
        });

    final long checkpointId = 2;
    final long checkpointPosition = 20;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then
    assertThat(checkpoint).hasValue(checkpointId);
    assertThat(checkpointType).hasValue(CheckpointType.MANUAL_BACKUP);
  }

  @Test
  void shouldNotifyListenerWhenReplayed() {
    // given
    final AtomicLong checkpoint = new AtomicLong();
    final AtomicReference<CheckpointType> checkpointType = new AtomicReference<>();
    processor.addCheckpointListener(
        (checkpointId, type) -> {
          checkpoint.set(checkpointId);
          checkpointType.set(type);
        });

    final long checkpointId = 3;
    final long checkpointPosition = 10;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 1,
            checkpointPosition,
            CheckpointIntent.CREATED,
            RecordType.EVENT,
            value);

    // when
    processor.replay(record);

    // then
    assertThat(checkpoint).hasValue(checkpointId);
    assertThat(checkpointType).hasValue(CheckpointType.MANUAL_BACKUP);
  }

  @Test
  void shouldNotifyListenerOnInit() {
    // given
    final RecordProcessorContextImpl context = createContext(null, zeebedb);
    processor = new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), true);
    processor.setScalingInProgressSupplier(scalingInProgress::get);
    processor.setPartitionCountSupplier(dynamicPartitionCount::get);
    final long checkpointId = 3;
    final long checkpointPosition = 30;
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, Instant.now().toEpochMilli(), CheckpointType.MARKER);

    // when
    final AtomicLong checkpoint = new AtomicLong();
    final AtomicReference<CheckpointType> checkpointType = new AtomicReference<>();
    processor.addCheckpointListener(
        (id, type) -> {
          checkpoint.set(id);
          checkpointType.set(type);
        });
    processor.init(context);

    // then
    assertThat(checkpoint).hasValue(checkpointId);
    assertThat(checkpointType).hasValue(CheckpointType.MARKER);
  }

  @Test
  void shouldNotifyWhenListenerIsRegistered() {
    // given
    final long checkpointId = 3;
    final long checkpointPosition = 30;
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, Instant.now().toEpochMilli(), CheckpointType.MARKER);

    doAnswer(
            invocation -> {
              final Runnable callback = (Runnable) invocation.getArguments()[1];
              callback.run();
              return null;
            })
        .when(executor)
        .runDelayed(any(), any(Runnable.class));

    // when
    final AtomicLong checkpoint = new AtomicLong();
    final AtomicReference<CheckpointType> checkpointType = new AtomicReference<>();
    processor.addCheckpointListener(
        (id, type) -> {
          checkpoint.set(id);
          checkpointType.set(type);
        });

    // then
    assertThat(checkpoint).hasValue(checkpointId);
    assertThat(checkpointType).hasValue(CheckpointType.MARKER);
  }

  @Test
  void shouldConfirmBackupWhenBackupIdIsNewer() {
    // given
    final var currentBackupId = 5;
    final var currentBackupPosition = 50;
    final var timestamp = Instant.now().toEpochMilli();
    state.setLatestBackupInfo(
        currentBackupId, currentBackupPosition, timestamp, CheckpointType.MANUAL_BACKUP, -1L);

    final var newCheckpointId = 10;
    final var newCheckpointPosition = 100;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(newCheckpointId)
            .setCheckpointPosition(newCheckpointPosition)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP);
    final var record =
        new MockTypedCheckpointRecord(
            newCheckpointPosition + 10,
            0,
            CheckpointIntent.CONFIRM_BACKUP,
            RecordType.COMMAND,
            value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.CONFIRMED_BACKUP, Event::intent)
        .returns(RecordType.EVENT, Event::type)
        .returns(value, Event::value);
    assertThat(state.getLatestBackupId()).isEqualTo(newCheckpointId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(newCheckpointPosition);
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(record.getTimestamp());
    assertThat(state.getLatestBackupType()).isEqualTo(CheckpointType.SCHEDULED_BACKUP);
  }

  @Test
  void shouldRejectBackupWhenBackupIdIsOlder() {
    // given
    final var currentBackupId = 10;
    final var currentBackupPosition = 100;
    state.setLatestBackupInfo(
        currentBackupId,
        currentBackupPosition,
        Instant.now().toEpochMilli(),
        CheckpointType.MARKER,
        -1L);

    final var oldCheckpointId = 5;
    final var oldCheckpointPosition = 50;
    final var value = new CheckpointRecord().setCheckpointId(oldCheckpointId);
    final var record =
        new MockTypedCheckpointRecord(
            oldCheckpointPosition, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then - command rejection is written
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.CONFIRM_BACKUP, Event::intent)
        .returns(RecordType.COMMAND_REJECTION, Event::type)
        .returns(value, Event::value);
  }

  @Test
  void shouldRejectBackupWhenBackupIdIsSame() {
    // given
    final var currentBackupId = 10;
    final var currentBackupPosition = 100;
    state.setLatestBackupInfo(
        currentBackupId,
        currentBackupPosition,
        Instant.now().toEpochMilli(),
        CheckpointType.MANUAL_BACKUP,
        -1L);

    final var sameCheckpointId = 10;
    final var sameCheckpointPosition = 100;
    final var value = new CheckpointRecord().setCheckpointId(sameCheckpointId);
    final var record =
        new MockTypedCheckpointRecord(
            sameCheckpointPosition, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then - command rejection is written
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.CONFIRM_BACKUP, Event::intent)
        .returns(RecordType.COMMAND_REJECTION, Event::type)
        .returns(value, Event::value);
  }

  @Test
  void shouldConfirmBackupWhenNoBackupExists() {
    // given - no backup exists (state is empty)
    final var newCheckpointId = 5;
    final var newCheckpointPosition = 50;
    final var value = new CheckpointRecord().setCheckpointId(newCheckpointId);
    final var record =
        new MockTypedCheckpointRecord(
            newCheckpointPosition, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then - followup event is written
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.CONFIRMED_BACKUP, Event::intent)
        .returns(RecordType.EVENT, Event::type)
        .returns(value, Event::value);
  }

  @Test
  void shouldStartNewRangeWhenFirstBackupConfirmed() {
    // given
    final var newCheckpointId = 5;
    final var newCheckpointPosition = 50;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(newCheckpointId)
            .setCheckpointPosition(newCheckpointPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setFirstLogPosition(-1);
    final var record =
        new MockTypedCheckpointRecord(
            newCheckpointPosition, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then — a new range [5, 5] is created in the backup ranges CF
    assertThat(backupRangeState.getAllRanges())
        .containsExactly(new BackupRange(newCheckpointId, newCheckpointId));
  }

  @Test
  void shouldExtendRangeWhenSubsequentBackupConfirmed() {
    // given — first backup creates a range [5, 5]
    final var currentBackupId = 5;
    final var currentBackupPosition = 50;
    final var timestamp = Instant.now().toEpochMilli();
    state.setLatestBackupInfo(
        currentBackupId, currentBackupPosition, timestamp, CheckpointType.MANUAL_BACKUP, -1L);
    // Seed the range state so the extend can find the existing range
    backupRangeState.startNewRange(currentBackupId);

    final var newCheckpointId = 10;
    final var newCheckpointPosition = 100;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(newCheckpointId)
            .setCheckpointPosition(newCheckpointPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setFirstLogPosition(currentBackupPosition); // position 50, so 50 <= 50+1 is true
    final var record =
        new MockTypedCheckpointRecord(
            newCheckpointPosition, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then — the range is extended to [5, 10]
    assertThat(backupRangeState.getAllRanges())
        .containsExactly(new BackupRange(currentBackupId, newCheckpointId));
  }

  @Test
  void shouldScheduleFromConfirmationButRestoreFromCreationAfterASlowUpload() {
    // given
    final long creationTime = 10_000L;
    final var backup =
        confirmBackupCommand(1, 10, 1)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setCheckpointTimestamp(creationTime);
    final var confirmation =
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, backup);

    // when
    processor.process(confirmation, resultBuilder);

    // then
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(confirmation.getTimestamp());
    assertThat(checkpointMetadataState.getAllCheckpoints())
        .extracting(Checkpoint::checkpointTimestamp)
        .containsExactly(creationTime);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldPreserveCheckpointOrderOnReplayWhenBackupIsConfirmedAfterANewerMarker(
      final boolean supportedAtCreation) throws Exception {
    // given
    when(formatGate.allReplicasSupport811Records()).thenReturn(supportedAtCreation);
    final var earlierMarker = createCommand(1, CheckpointType.MARKER);
    final var backup = createCommand(2, CheckpointType.MANUAL_BACKUP);
    final var laterMarker = createCommand(3, CheckpointType.MARKER);
    final var earlierCreated = processCreate(earlierMarker);
    final var backupCreated = processCreate(backup);
    when(formatGate.allReplicasSupport811Records()).thenReturn(true);
    final var laterCreated = processCreate(laterMarker);
    final var confirmation =
        confirmBackupCommand(2, backup.getPosition(), 1)
            .setCheckpointTimestamp(backup.getTimestamp());

    // when
    final var result =
        processor.process(
            new MockTypedCheckpointRecord(
                60, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, confirmation),
            resultBuilder);
    result.getPostCommitTasks().forEach(PostCommitTask::flush);

    // then
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(60_000L);
    assertThat(state.getLatestCheckpointTimestamp()).isEqualTo(laterMarker.getTimestamp());
    final var synced = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager).syncMetadata(synced.capture());
    assertThat(synced.getValue().checkpoints())
        .isEqualTo(checkpointMetadataState.getAllCheckpoints())
        .extracting(Checkpoint::checkpointTimestamp)
        .containsExactly(
            earlierMarker.getTimestamp(), backup.getTimestamp(), laterMarker.getTimestamp());

    try (final var follower = Follower.open(database.resolve("follower"))) {
      // The backup command was already queued when the earlier marker's event was appended.
      follower.replay(earlierCreated, 21, earlierMarker.getPosition());
      follower.replay(backupCreated, 22, backup.getPosition());
      follower.replay(laterCreated, 31, laterMarker.getPosition());
      follower.replay(confirmedBackupEvent(), 61, 60);
      final var metadata =
          new DbCheckpointMetadataState(follower.db(), follower.db().createContext());
      if (supportedAtCreation) {
        assertThat(metadata.getAllCheckpoints()).isEqualTo(synced.getValue().checkpoints());
      } else {
        // The unstamped marker's exact creation time is lost, but it predates the backup.
        assertThat(metadata.getAllCheckpoints())
            .extracting(Checkpoint::checkpointTimestamp)
            .containsExactly(
                backup.getTimestamp(), backup.getTimestamp(), laterMarker.getTimestamp());
      }
      assertThat(follower.state().getLatestCheckpointTimestamp())
          .isEqualTo(laterMarker.getTimestamp());
      assertThat(follower.state().getLatestBackupTimestamp()).isEqualTo(61_000L);
    }
  }

  @Test
  void shouldRefreshRecoveredMarkersWhenTheFirstStampedCreateOverlapsTheirAppendTimes() {
    // given - two legacy marker events appended after the next queued CREATE
    checkpointMetadataState.addMarkerCheckpoint(1, 10, 11_000);
    checkpointMetadataState.addMarkerCheckpoint(2, 20, 41_000);
    checkpointMetadataState.addMarkerCheckpoint(3, 30, 42_000);
    state.setLatestCheckpointInfo(3, 30, 42_000, CheckpointType.MARKER);
    processor.onRecovered(mock(ReadonlyStreamProcessorContext.class));
    when(formatGate.allReplicasSupport811Records()).thenReturn(true);

    // when
    processor
        .process(createCommand(4, CheckpointType.MARKER), resultBuilder)
        .getPostCommitTasks()
        .forEach(PostCommitTask::flush);

    // then
    final var recorded = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager, times(2)).recordMetadata(recorded.capture());
    assertThat(recorded.getValue().checkpoints())
        .isEqualTo(checkpointMetadataState.getAllCheckpoints())
        .extracting(Checkpoint::checkpointTimestamp)
        .containsExactly(11_000L, 40_000L, 40_000L, 40_000L);
  }

  private Event processCreate(final MockTypedCheckpointRecord command) {
    final var result =
        (MockProcessingResult) processor.process(command, new MockProcessingResultBuilder());
    return result.records().getFirst();
  }

  @Test
  void shouldProcessAndReplayExplicitContinuityAsRecordVersionTwo() throws Exception {
    // given - a confirmation whose first log position is a newer standalone snapshot boundary,
    // but whose log was verified to continue the latest backup at position 50
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    final var command = confirmBackupCommand(10, 100, 80).setContiguousWithBackupPosition(50);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, command),
        resultBuilder);

    // then - the leader writes a version 2 event and extends the range
    final var event = confirmedBackupEvent();
    assertThat(event.recordVersion())
        .isEqualTo(CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);
    assertThat(backupRangeState.getAllRanges()).containsExactly(new BackupRange(5, 10));

    // then - a follower replaying the written event reaches the same range
    try (final var follower = Follower.open(database.resolve("follower"))) {
      givenLatestBackupWithRange(follower.state(), follower.ranges(), 5, 50);
      follower.replay(event, 101, 100);
      assertThat(follower.ranges().getAllRanges()).containsExactly(new BackupRange(5, 10));
    }
  }

  @Test
  void shouldProcessAndReplayVerifiedGapAsRecordVersionTwo() throws Exception {
    // given - a confirmation whose first log position is adjacent to the latest backup, but whose
    // log was verified to miss entries after it
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    final var command =
        confirmBackupCommand(10, 100, 51)
            .setContiguousWithBackupPosition(CheckpointRecord.NOT_CONTIGUOUS);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, command),
        resultBuilder);

    // then - the leader writes a version 2 event and starts a new range
    final var event = confirmedBackupEvent();
    assertThat(event.recordVersion())
        .isEqualTo(CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);
    assertThat(backupRangeState.getAllRanges())
        .containsExactly(new BackupRange(5, 5), new BackupRange(10, 10));

    // then - a follower replaying the written event reaches the same ranges
    try (final var follower = Follower.open(database.resolve("follower"))) {
      givenLatestBackupWithRange(follower.state(), follower.ranges(), 5, 50);
      follower.replay(event, 101, 100);
      assertThat(follower.ranges().getAllRanges())
          .containsExactly(new BackupRange(5, 5), new BackupRange(10, 10));
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {-1, 0, 51, 80})
  void shouldRecordSplitForMissingOrNonOverlappingLegacyBoundary(final long firstLogPosition)
      throws Exception {
    // given - the last replica upgrades after processor initialization
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    when(formatGate.allReplicasSupport811Records()).thenReturn(true);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100,
            0,
            CheckpointIntent.CONFIRM_BACKUP,
            RecordType.COMMAND,
            confirmBackupCommand(10, 100, firstLogPosition)),
        resultBuilder);

    // then - even a follower with a closed version gate replays the recorded decision
    final var event = confirmedBackupEvent();
    assertThat(event.recordVersion())
        .isEqualTo(CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);
    final var confirmation = (CheckpointRecord) event.value();
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(firstLogPosition);
    assertThat(confirmation.getContiguousWithBackupPosition())
        .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
    assertThat(backupRangeState.getAllRanges())
        .containsExactly(new BackupRange(5, 5), new BackupRange(10, 10));
    try (final var follower = Follower.open(database.resolve("follower"))) {
      givenLatestBackupWithRange(follower.state(), follower.ranges(), 5, 50);
      follower.replay(event, 101, 100);
      assertThat(follower.ranges().getAllRanges()).isEqualTo(backupRangeState.getAllRanges());
    }
  }

  @Test
  void shouldPreserveCheckpointFieldsWhenSplittingABackupRange() {
    // given
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    when(formatGate.allReplicasSupport811Records()).thenReturn(true);
    final var command =
        confirmBackupCommand(10, 100, 51)
            .setCheckpointTimestamp(90_000L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setSnapshotId("snapshot-10")
            .setNumberOfPartitions(3);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            110, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, command),
        resultBuilder);

    // then
    final var confirmation = (CheckpointRecord) confirmedBackupEvent().value();
    assertThat(confirmation.getContiguousWithBackupPosition())
        .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
    assertThat(command.getContiguousWithBackupPosition()).isEqualTo(-1);
    assertThat(confirmation.getCheckpointTimestamp()).isEqualTo(90_000L);
    assertThat(confirmation.getCheckpointId()).isEqualTo(10);
    assertThat(confirmation.getCheckpointPosition()).isEqualTo(100);
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(51);
    assertThat(confirmation.getCheckpointType()).isEqualTo(CheckpointType.SCHEDULED_BACKUP);
    assertThat(confirmation.getSnapshotId()).isEqualTo("snapshot-10");
    assertThat(confirmation.getNumberOfPartitions()).isEqualTo(3);
  }

  @Test
  void shouldExtendOverlappingLegacyBackupWithoutClaimingVerifiedContinuity() {
    // given
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    when(formatGate.allReplicasSupport811Records()).thenReturn(true);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100,
            0,
            CheckpointIntent.CONFIRM_BACKUP,
            RecordType.COMMAND,
            confirmBackupCommand(10, 100, 50)),
        resultBuilder);

    // then
    final var confirmation = (CheckpointRecord) confirmedBackupEvent().value();
    assertThat(confirmation.getContiguousWithBackupPosition()).isEqualTo(-1);
    assertThat(backupRangeState.getAllRanges()).containsExactly(new BackupRange(5, 10));
  }

  @Test
  void shouldJoinAdjacentLegacyBackupsAsRecordVersionOneDuringUpgrade() {
    // given - older replicas join adjacent positions regardless of record version
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    final var command = confirmBackupCommand(10, 100, 51);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, command),
        resultBuilder);

    // then - replicas that ignore the record version replay it the same, so it stays version 1
    assertThat(confirmedBackupEvent().recordVersion()).isEqualTo(1);
    assertThat(backupRangeState.getAllRanges()).containsExactly(new BackupRange(5, 10));
  }

  @Test
  void shouldProcessAndReplayLegacyConfirmationAsRecordVersionOne() throws Exception {
    // given - a confirmation without verified continuity whose first log position leaves a gap
    givenLatestBackupWithRange(state, backupRangeState, 5, 50);
    final var command = confirmBackupCommand(10, 100, 80);

    // when
    processor.process(
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, command),
        resultBuilder);

    // then - the leader writes a version 1 event and starts a new range
    final var event = confirmedBackupEvent();
    assertThat(event.recordVersion()).isEqualTo(1);
    assertThat(backupRangeState.getAllRanges())
        .containsExactly(new BackupRange(5, 5), new BackupRange(10, 10));

    // then - replaying a version 1 event keeps legacy semantics even if it carries a verified
    // position, so replicas that wrote it before the field existed replay deterministically
    try (final var follower = Follower.open(database.resolve("follower"))) {
      givenLatestBackupWithRange(follower.state(), follower.ranges(), 5, 50);
      ((CheckpointRecord) event.value()).setContiguousWithBackupPosition(50);
      follower.replay(event, 101, 100);
      assertThat(follower.ranges().getAllRanges())
          .containsExactly(new BackupRange(5, 5), new BackupRange(10, 10));
    }
  }

  @Test
  void shouldRecordBackupRangeSplitMetricOnlyWhenStartingNewRangeAfterExistingBackup()
      throws Exception {
    // given - first confirmed backup starts the initial range (not a split)
    final var first = confirmBackupCommand(5, 50, 1);
    processor.process(
        new MockTypedCheckpointRecord(
            50, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, first),
        resultBuilder);
    assertThat(meterRegistry.get("zeebe.backup.range.splits").counter().count()).isZero();

    // when - contiguous backup extends the range (not a split)
    final var contiguous = confirmBackupCommand(8, 80, 51).setContiguousWithBackupPosition(50);
    processor.process(
        new MockTypedCheckpointRecord(
            80, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, contiguous),
        resultBuilder);
    assertThat(meterRegistry.get("zeebe.backup.range.splits").counter().count()).isZero();

    // when - verified non-contiguous backup starts a new range (range split #1)
    final var verifiedGap =
        confirmBackupCommand(10, 100, 81)
            .setContiguousWithBackupPosition(CheckpointRecord.NOT_CONTIGUOUS);
    processor.process(
        new MockTypedCheckpointRecord(
            100, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, verifiedGap),
        resultBuilder);
    assertThat(meterRegistry.get("zeebe.backup.range.splits").counter().count()).isEqualTo(1.0);

    // when - legacy backup with a firstLogPosition gap starts a new range (range split #2)
    final var legacyGap = confirmBackupCommand(12, 140, 120);
    processor.process(
        new MockTypedCheckpointRecord(
            140, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, legacyGap),
        resultBuilder);
    assertThat(meterRegistry.get("zeebe.backup.range.splits").counter().count()).isEqualTo(2.0);

    // then - replaying the range-split event on a follower does not increment the metric
    final var splitEvent =
        ((MockProcessingResult) resultBuilder.build())
            .records().stream()
                .filter(
                    e ->
                        e.intent() == CheckpointIntent.CONFIRMED_BACKUP
                            && ((CheckpointRecord) e.value()).getCheckpointId() == 10L)
                .findFirst()
                .orElseThrow();
    try (final var follower = Follower.open(database.resolve("follower-split-metric"))) {
      givenLatestBackupWithRange(follower.state(), follower.ranges(), 8, 80);
      follower.replay(splitEvent, 101, 100);
      assertThat(follower.meterRegistry().get("zeebe.backup.range.splits").counter().count())
          .isZero();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void shouldNotInferCatalogEligibilityOrBoundsFromLegacyReplay(final int version) {
    // given
    final var catalog = new DbBackupCatalog(zeebedb, zeebedb.createContext());
    final var checkpoint =
        new CheckpointRecord()
            .setCheckpointId(7)
            .setCheckpointPosition(10)
            .setNumberOfPartitions(3)
            .setCheckpointTimestamp(1000);
    processor.replay(
        new MockTypedCheckpointRecord(
            11, 10, CheckpointIntent.CREATED, RecordType.EVENT, checkpoint));
    assertThatThrownBy(() -> catalog.cancel(7, 10)).hasMessageContaining("no pending CREATE");

    // when
    final var confirmation = confirmBackupCommand(7, 10, 1);
    processor.replay(
        new MockTypedCheckpointRecord(
            21,
            20,
            CheckpointIntent.CONFIRMED_BACKUP,
            RecordType.EVENT,
            confirmation,
            -1,
            -1,
            version));

    // then
    assertThat(state.getLatestBackupId()).isEqualTo(7);
    assertThat(backupRangeState.getAllRanges()).containsExactly(new BackupRange(7, 7));
    assertThatThrownBy(catalog::head).hasMessageContaining("No backup catalog created");
  }

  @Test
  void shouldReplayConfirmedBackupRecord() {
    // given
    final var backupId = 15;
    final var backupPosition = 150;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(backupId)
            .setCheckpointPosition(backupPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final var record =
        new MockTypedCheckpointRecord(
            backupPosition + 1,
            backupPosition,
            CheckpointIntent.CONFIRMED_BACKUP,
            RecordType.EVENT,
            value);

    // when
    processor.replay(record);

    // then - backup state is updated
    assertThat(state.getLatestBackupId()).isEqualTo(backupId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(backupPosition);
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(record.getTimestamp());
    assertThat(state.getLatestBackupType()).isEqualTo(CheckpointType.MANUAL_BACKUP);
  }

  @Test
  void shouldReplayConfirmedBackupRecordWithoutAffectingCheckpointState() {
    // given
    final var checkpointId = 20;
    final var checkpointPosition = 200;
    final var timestamp = Instant.now().toEpochMilli();
    state.setLatestCheckpointInfo(
        checkpointId, checkpointPosition, timestamp, CheckpointType.MARKER);

    final var backupId = 15;
    final var backupPosition = 150;
    final var value =
        new CheckpointRecord().setCheckpointId(backupId).setCheckpointPosition(backupPosition);
    final var record =
        new MockTypedCheckpointRecord(
            backupPosition + 1,
            backupPosition,
            CheckpointIntent.CONFIRMED_BACKUP,
            RecordType.EVENT,
            value);

    // when
    processor.replay(record);

    // then - backup state is updated
    assertThat(state.getLatestBackupId()).isEqualTo(backupId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(backupPosition);
    // then - checkpoint state is unchanged
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
    assertThat(state.getLatestCheckpointTimestamp()).isEqualTo(timestamp);
    assertThat(state.getLatestCheckpointType()).isEqualTo(CheckpointType.MARKER);
  }

  @Test
  void shouldRejectCheckpointCreationWhenScalingInProgress() {
    // given
    final long checkpointId = 1;
    final long checkpointPosition = 10;
    final CheckpointRecord value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord record =
        new MockTypedCheckpointRecord(
            checkpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value, 1, 1);
    final var backupDescriptor = BackupDescriptorImpl.from(record, -1, dynamicPartitionCount.get());

    // Set up scaling in progress supplier to return true
    scalingInProgress.set(true);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then
    // backup is not triggered
    verify(backupManager, never()).takeBackup(eq(checkpointId), eq(backupDescriptor));
    // verify that failed backup is taken
    verify(backupManager, times(1))
        .createFailedBackup(
            checkpointId,
            backupDescriptor,
            "Cannot create checkpoint while scaling is in progress");

    // rejection response is sent
    assertThat(result.response()).isNotNull();
    final var rejectionEvent = result.response();
    assertThat(rejectionEvent.intent()).isEqualTo(CheckpointIntent.CREATE);
    assertThat(rejectionEvent.recordType()).isEqualTo(RecordType.COMMAND_REJECTION);
    assertThat(rejectionEvent.rejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejectionEvent.rejectionReason())
        .isEqualTo("Cannot create checkpoint while scaling is in progress");

    // state is updated
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
  }

  @Test
  void shouldUpdatePartitionCountDynamically() {
    // given
    final long firstCheckpointId = 1;
    final long firstCheckpointPosition = 10;
    final int firstPartitionCount = 3;
    dynamicPartitionCount.set(firstPartitionCount);

    final CheckpointRecord firstValue =
        new CheckpointRecord()
            .setCheckpointId(firstCheckpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord firstRecord =
        new MockTypedCheckpointRecord(
            firstCheckpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, firstValue);
    var backupDescriptor = BackupDescriptorImpl.from(firstRecord, -1, firstPartitionCount);

    // when - first checkpoint creation
    processor.process(firstRecord, resultBuilder);

    // then - first backup uses first partition count
    verify(backupManager, times(1)).takeBackup(eq(firstCheckpointId), eq(backupDescriptor));

    // given - change partition count
    final long secondCheckpointId = 2;
    final long secondCheckpointPosition = 20;
    final int secondPartitionCount = 7; // Changed partition count
    dynamicPartitionCount.set(secondPartitionCount);

    final CheckpointRecord secondValue =
        new CheckpointRecord()
            .setCheckpointId(secondCheckpointId)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final MockTypedCheckpointRecord secondRecord =
        new MockTypedCheckpointRecord(
            secondCheckpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, secondValue);
    backupDescriptor = BackupDescriptorImpl.from(secondRecord, -1, secondPartitionCount);

    // when - second checkpoint creation
    processor.process(secondRecord, resultBuilder);

    // then - second backup uses updated partition count
    verify(backupManager, times(1)).takeBackup(eq(secondCheckpointId), eq(backupDescriptor));
  }

  @Test
  void shouldProcessCheckpointWithNoTimestampAndType() {
    // given
    final var backupId = 15;
    final var backupPosition = 150;
    final var value =
        new CheckpointRecord().setCheckpointId(backupId).setCheckpointPosition(backupPosition);
    final var record =
        new MockTypedCheckpointRecord(
            backupPosition + 1,
            backupPosition,
            CheckpointIntent.CONFIRM_BACKUP,
            RecordType.COMMAND,
            value);

    // when
    processor.process(record, resultBuilder);

    // then - backup state is updated
    assertThat(state.getLatestBackupId()).isEqualTo(backupId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(backupPosition);
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(record.getTimestamp());
    assertThat(state.getLatestBackupType()).isEqualTo(CheckpointType.MANUAL_BACKUP);
  }

  @Test
  void shouldTakeBackupWithSnapshotReservedForCheckpoint() {
    // given
    final var value =
        new CheckpointRecord()
            .setCheckpointId(1)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setSnapshotId("reserved-snapshot");
    final var record =
        new MockTypedCheckpointRecord(10, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then
    verify(backupManager)
        .takeBackup(
            eq(1L),
            argThat(
                descriptor -> descriptor.snapshotId().equals(Optional.of("reserved-snapshot"))));
    verify(backupManager, never()).releaseSnapshotReservation(anyLong(), any());
    final var created = (CheckpointRecord) result.records().getFirst().value();
    assertThat(created.getSnapshotId()).isEqualTo("reserved-snapshot");
  }

  @Test
  void shouldReleaseSnapshotReservationWhenCheckpointIsIgnored() {
    // given
    state.setLatestCheckpointInfo(1, 10, Instant.now().toEpochMilli(), CheckpointType.MARKER);
    final var value =
        new CheckpointRecord()
            .setCheckpointId(1)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setSnapshotId("reserved-snapshot");
    final var record =
        new MockTypedCheckpointRecord(20, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then
    verify(backupManager).releaseSnapshotReservation(1L, "reserved-snapshot");
  }

  @Test
  void shouldCreateFailedBackupWithReservedSnapshotWhenScalingInProgress() {
    // given
    scalingInProgress.set(true);
    final var value =
        new CheckpointRecord()
            .setCheckpointId(1)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setSnapshotId("reserved-snapshot");
    final var record =
        new MockTypedCheckpointRecord(
            10, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value, 1, 1);

    // when
    processor.process(record, resultBuilder);

    // then
    verify(backupManager)
        .createFailedBackup(
            eq(1L),
            argThat(descriptor -> descriptor.snapshotId().equals(Optional.of("reserved-snapshot"))),
            any());
    verify(backupManager, never()).releaseSnapshotReservation(anyLong(), any());
  }

  @Test
  void shouldNotReleaseSnapshotReservationWhenCheckpointHasNoSnapshot() {
    // given
    state.setLatestCheckpointInfo(1, 10, Instant.now().toEpochMilli(), CheckpointType.MARKER);
    final var value =
        new CheckpointRecord().setCheckpointId(1).setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final var record =
        new MockTypedCheckpointRecord(20, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then
    verify(backupManager, never()).releaseSnapshotReservation(anyLong(), any());
  }

  @Test
  void shouldNotTakeBackupOnMarkerCheckpoints() {
    // given
    final var backupId = 15L;
    final var backupPosition = 150;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(backupId)
            .setCheckpointPosition(backupPosition)
            .setCheckpointType(CheckpointType.MARKER);
    final var record =
        new MockTypedCheckpointRecord(
            backupPosition + 1, backupPosition, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then
    verify(backupManager, times(0)).takeBackup(eq(backupId), any());
  }

  @Test
  void shouldNotStoreMarkerMetadataWhenRuntimeTrackingDisabled() {
    // given
    final RecordProcessorContextImpl context = createContext(executor, zeebedb);
    final var processorWithoutRuntimeTracking =
        new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), false);
    processorWithoutRuntimeTracking.setScalingInProgressSupplier(scalingInProgress::get);
    processorWithoutRuntimeTracking.setPartitionCountSupplier(dynamicPartitionCount::get);
    processorWithoutRuntimeTracking.init(context);

    final var checkpointId = 101L;
    final var checkpointPosition = 1001L;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointType(CheckpointType.MARKER);
    final var record =
        new MockTypedCheckpointRecord(
            checkpointPosition, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processorWithoutRuntimeTracking.process(record, new MockProcessingResultBuilder());

    // then
    assertThat(state.getLatestCheckpointId()).isEqualTo(checkpointId);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(checkpointPosition);
    assertThat(checkpointMetadataState.getCheckpoint(checkpointId)).isNull();
  }

  @Test
  void shouldNotStoreBackupMetadataAndRangesWhenRuntimeTrackingDisabled() {
    // given
    final RecordProcessorContextImpl context = createContext(executor, zeebedb);
    final var processorWithoutRuntimeTracking =
        new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), false);
    processorWithoutRuntimeTracking.setScalingInProgressSupplier(scalingInProgress::get);
    processorWithoutRuntimeTracking.setPartitionCountSupplier(dynamicPartitionCount::get);
    processorWithoutRuntimeTracking.init(context);

    final var checkpointId = 202L;
    final var checkpointPosition = 2002L;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP)
            .setFirstLogPosition(2000L);
    final var record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 1, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    processorWithoutRuntimeTracking.process(record, new MockProcessingResultBuilder());

    // then
    assertThat(state.getLatestBackupId()).isEqualTo(checkpointId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(checkpointPosition);
    assertThat(checkpointMetadataState.getCheckpoint(checkpointId)).isNull();
    assertThat(backupRangeState.getAllRanges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"SCHEDULED_BACKUP", "MANUAL_BACKUP"})
  void shouldTakeBackupOnBackupType(final String checkpointType) {
    // given
    final var backupId = 15L;
    final var backupPosition = 150;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(backupId)
            .setCheckpointPosition(backupPosition)
            .setCheckpointType(CheckpointType.valueOf(checkpointType));
    final var record =
        new MockTypedCheckpointRecord(
            backupPosition + 1, backupPosition, CheckpointIntent.CREATE, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then
    verify(backupManager, times(1)).takeBackup(eq(backupId), any());
  }

  @Test
  void shouldClearLatestBackupOnDeletionOfOnlyBackup() {
    // given — checkpoint 5 is the only and latest backup
    final var checkpointId = 5L;
    final var timestamp = Instant.now().toEpochMilli();
    checkpointMetadataState.addBackupCheckpoint(
        checkpointId, 50, timestamp, CheckpointType.MANUAL_BACKUP, 40);
    backupRangeState.startNewRange(checkpointId);
    state.setLatestBackupInfo(checkpointId, 50, timestamp, CheckpointType.MANUAL_BACKUP, 40);

    final var value = new CheckpointRecord().setCheckpointId(checkpointId);
    final var record =
        new MockTypedCheckpointRecord(
            60, 0, CheckpointIntent.DELETE_BACKUP, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then — latest backup is cleared (no predecessor exists)
    assertThat(state.getLatestBackupId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);
  }

  @Test
  void shouldDeleteNonExistingBackup() {
    // when
    final MockProcessingResult processingResult =
        (MockProcessingResult)
            processor.process(
                new MockTypedCheckpointRecord(
                    60,
                    0,
                    CheckpointIntent.DELETE_BACKUP,
                    RecordType.COMMAND,
                    new CheckpointRecord().setCheckpointId(100)),
                resultBuilder);

    // then - processing is successful
    assertThat(processingResult.records())
        .singleElement()
        .satisfies(
            record -> assertThat(record).returns(CheckpointIntent.DELETED_BACKUP, Event::intent));
  }

  @Test
  void shouldRollBackToPredecessorOnDeletionOfLatestBackup() {
    // given — two backups: 5 (older) and 10 (latest)
    final var firstId = 5L;
    final var secondId = 10L;
    final var firstTimestamp = Instant.now().toEpochMilli();
    final var secondTimestamp = firstTimestamp + 1000;
    checkpointMetadataState.addBackupCheckpoint(
        firstId, 50, firstTimestamp, CheckpointType.MANUAL_BACKUP, 40);
    checkpointMetadataState.addBackupCheckpoint(
        secondId, 100, secondTimestamp, CheckpointType.SCHEDULED_BACKUP, 50);
    backupRangeState.startNewRange(firstId);
    backupRangeState.updateRangeEnd(firstId, secondId);
    state.setLatestBackupInfo(secondId, 100, secondTimestamp, CheckpointType.SCHEDULED_BACKUP, 50);

    final var value = new CheckpointRecord().setCheckpointId(secondId);
    final var record =
        new MockTypedCheckpointRecord(
            110, 0, CheckpointIntent.DELETE_BACKUP, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then — latest backup rolled back to predecessor (checkpoint 5)
    assertThat(state.getLatestBackupId()).isEqualTo(firstId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(50);
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(firstTimestamp);
    assertThat(state.getLatestBackupType()).isEqualTo(CheckpointType.MANUAL_BACKUP);
    assertThat(state.getLatestBackupFirstLogPosition()).isEqualTo(40);
  }

  @Test
  void shouldNotAffectLatestBackupOnDeletionOfOlderBackup() {
    // given — two backups: 5 (older) and 10 (latest), delete 5
    final var firstId = 5L;
    final var secondId = 10L;
    final var firstTimestamp = Instant.now().toEpochMilli();
    final var secondTimestamp = firstTimestamp + 1000;
    checkpointMetadataState.addBackupCheckpoint(
        firstId, 50, firstTimestamp, CheckpointType.MANUAL_BACKUP, 40);
    checkpointMetadataState.addBackupCheckpoint(
        secondId, 100, secondTimestamp, CheckpointType.SCHEDULED_BACKUP, 50);
    backupRangeState.startNewRange(firstId);
    backupRangeState.updateRangeEnd(firstId, secondId);
    state.setLatestBackupInfo(secondId, 100, secondTimestamp, CheckpointType.SCHEDULED_BACKUP, 50);

    final var value = new CheckpointRecord().setCheckpointId(firstId);
    final var record =
        new MockTypedCheckpointRecord(
            110, 0, CheckpointIntent.DELETE_BACKUP, RecordType.COMMAND, value);

    // when
    processor.process(record, resultBuilder);

    // then — latest backup is unchanged (deleted backup was not the latest)
    assertThat(state.getLatestBackupId()).isEqualTo(secondId);
    assertThat(state.getLatestBackupPosition()).isEqualTo(100);
    assertThat(state.getLatestBackupTimestamp()).isEqualTo(secondTimestamp);
    assertThat(state.getLatestBackupType()).isEqualTo(CheckpointType.SCHEDULED_BACKUP);
    assertThat(state.getLatestBackupFirstLogPosition()).isEqualTo(50);
  }

  @Test
  void shouldScheduleSyncPostCommitTaskOnConfirmBackup() {
    // given — a processor with a backup manager that supports sync
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);

    final var checkpointId = 5;
    final var checkpointPosition = 50;
    final var value =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointType(CheckpointType.MANUAL_BACKUP);
    final var record =
        new MockTypedCheckpointRecord(
            checkpointPosition + 10, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    final var result =
        (MockProcessingResult) syncProcessor.process(record, new MockProcessingResultBuilder());

    // then — a post-commit task is registered
    assertThat(result.postCommitTasks()).hasSize(1);

    // when — the post-commit task is executed
    result.postCommitTasks().forEach(PostCommitTask::flush);

    // then — task succeeds (fire-and-forget) and sync metadata is called
    verify(backupManager).syncMetadata(any(BackupMetadataSnapshot.class));
  }

  @Test
  void shouldNotScheduleSyncPostCommitTaskOnRejection() {
    // given — a processor with a backup manager and an existing newer backup
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);

    // Set a newer backup ID so the command will be rejected
    state.setLatestBackupInfo(
        10, 100, Instant.now().toEpochMilli(), CheckpointType.MANUAL_BACKUP, -1L);

    final var oldCheckpointId = 5;
    final var value = new CheckpointRecord().setCheckpointId(oldCheckpointId);
    final var record =
        new MockTypedCheckpointRecord(
            50, 0, CheckpointIntent.CONFIRM_BACKUP, RecordType.COMMAND, value);

    // when
    final var result =
        (MockProcessingResult) syncProcessor.process(record, new MockProcessingResultBuilder());

    // then — no post-commit task (command was rejected)
    assertThat(result.postCommitTasks()).isEmpty();
  }

  @Test
  void shouldOnlyRecordMetadataOnRecoveryEvenWithoutCheckpoints() {
    // given - a partition without checkpoints, e.g. after its backup state was cleared
    final var readonlyContext = mock(ReadonlyStreamProcessorContext.class);

    // when
    processor.onRecovered(readonlyContext);

    // then - recorded for the next write, but not written over metadata a restore may rely on
    verify(backupManager).failInProgressBackup(anyLong());
    verify(backupManager).recordMetadata(new BackupMetadataSnapshot(1, List.of(), List.of()));
    verify(backupManager, never()).syncMetadata(any(BackupMetadataSnapshot.class));
  }

  @Test
  void shouldRecordRecoveredStateOnRecoveryWithoutReadingItOnTheBackupActor() {
    // given - committed state replayed before recovery
    checkpointMetadataState.addBackupCheckpoint(
        1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L);
    backupRangeState.startNewRange(1L);

    // when
    processor.onRecovered(mock(ReadonlyStreamProcessorContext.class));

    // then - the snapshot read on the stream processor is handed over, not re-read later
    verify(backupManager)
        .recordMetadata(
            new BackupMetadataSnapshot(
                1,
                List.of(new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 1L, 1000L, 100L, 50L)),
                List.of(new BackupRange(1L, 1L))));
    verify(backupManager, never()).syncMetadata(any(BackupMetadataSnapshot.class));
    verify(backupManager, never()).syncMetadata();
  }

  @Test
  void shouldPublishIncreasingRevisionsForSuccessiveCommittedChanges() {
    // given
    processor.onRecovered(mock(ReadonlyStreamProcessorContext.class));
    final var confirm =
        new MockTypedCheckpointRecord(
            60,
            0,
            CheckpointIntent.CONFIRM_BACKUP,
            RecordType.COMMAND,
            new CheckpointRecord()
                .setCheckpointId(5)
                .setCheckpointPosition(50)
                .setCheckpointType(CheckpointType.MANUAL_BACKUP));
    final var clear =
        new MockTypedCheckpointRecord(
            70, 0, CheckpointIntent.CLEAR_STATE, RecordType.COMMAND, new CheckpointRecord());

    // when
    final var confirmed =
        (MockProcessingResult) processor.process(confirm, new MockProcessingResultBuilder());
    final var cleared =
        (MockProcessingResult) processor.process(clear, new MockProcessingResultBuilder());
    confirmed.postCommitTasks().forEach(PostCommitTask::flush);
    cleared.postCommitTasks().forEach(PostCommitTask::flush);

    // then
    final var recovered = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager).recordMetadata(recovered.capture());
    assertThat(recovered.getValue().revision()).isEqualTo(1L);
    final var published = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager, times(2)).syncMetadata(published.capture());
    assertThat(published.getAllValues())
        .extracting(BackupMetadataSnapshot::revision)
        .containsExactly(2L, 3L);
    assertThat(published.getAllValues().get(0).checkpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(5L);
    assertThat(published.getAllValues().get(1).checkpoints()).isEmpty();
  }

  @Test
  void shouldNotSyncMetadataOnRecoveryWhenRuntimeTrackingDisabled() {
    // given
    final var context = createContext(executor, zeebedb);
    final var processorWithoutRuntimeTracking =
        new CheckpointRecordsProcessor(backupManager, context.getMeterRegistry(), false);
    processorWithoutRuntimeTracking.setScalingInProgressSupplier(scalingInProgress::get);
    processorWithoutRuntimeTracking.setPartitionCountSupplier(dynamicPartitionCount::get);
    processorWithoutRuntimeTracking.init(context);

    // when
    processorWithoutRuntimeTracking.onRecovered(mock(ReadonlyStreamProcessorContext.class));

    // then - the state is only recorded, so a manual sync can write it
    verify(backupManager, never()).syncMetadata();
    verify(backupManager, never()).syncMetadata(any(BackupMetadataSnapshot.class));
    verify(backupManager).recordMetadata(any(BackupMetadataSnapshot.class));
  }

  @Test
  void shouldSyncMetadataAfterCommitOnMarkerCreationWhenEnabled() {
    // given
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(
            backupManager, context.getMeterRegistry(), true, UploadProgress.empty(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);
    backupRangeState.startNewRange(3L);

    // when
    final var result =
        (MockProcessingResult)
            syncProcessor.process(
                createCommand(10L, CheckpointType.MARKER), new MockProcessingResultBuilder());

    // then - only after the marker is committed is the metadata written, including the marker
    verify(backupManager, never()).syncMetadata(any(BackupMetadataSnapshot.class));
    assertThat(result.postCommitTasks()).hasSize(1);
    result.postCommitTasks().forEach(PostCommitTask::flush);
    verify(backupManager)
        .syncMetadata(
            argThat(
                (BackupMetadataSnapshot metadata) ->
                    metadata.ranges().equals(List.of(new BackupRange(3L, 3L)))
                        && metadata.checkpoints().stream()
                            .anyMatch(
                                checkpoint ->
                                    checkpoint.checkpointId() == 10L
                                        && checkpoint.checkpointType() == CheckpointType.MARKER)));
  }

  @Test
  void shouldAppendMarkersToTheRecoveredSnapshotWithoutReadingTheState() {
    // given
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(
            backupManager, context.getMeterRegistry(), true, UploadProgress.empty(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);
    checkpointMetadataState.addBackupCheckpoint(
        1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L);
    syncProcessor.onRecovered(mock(ReadonlyStreamProcessorContext.class));
    // a checkpoint the stream processor did not add is not picked up by appending markers
    checkpointMetadataState.addBackupCheckpoint(
        2L, 200L, 2000L, CheckpointType.SCHEDULED_BACKUP, 150L);

    // when
    final var result =
        (MockProcessingResult)
            syncProcessor.process(
                createCommand(10L, CheckpointType.MARKER), new MockProcessingResultBuilder());
    result.postCommitTasks().forEach(PostCommitTask::flush);

    // then
    final var published = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager).syncMetadata(published.capture());
    assertThat(published.getValue().revision()).isEqualTo(2);
    assertThat(published.getValue().checkpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(1L, 10L);
  }

  @Test
  void shouldNotPublishMarkerWhoseTransactionWasRolledBack() throws Exception {
    // given
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(
            backupManager, context.getMeterRegistry(), true, UploadProgress.empty(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);
    syncProcessor.onRecovered(mock(ReadonlyStreamProcessorContext.class));
    syncProcessor
        .process(createCommand(1L, CheckpointType.MARKER), new MockProcessingResultBuilder())
        .getPostCommitTasks()
        .forEach(PostCommitTask::flush);

    // marker 2 is processed, but its transaction is rolled back and the command rejected
    final var rolledBack = createCommand(2L, CheckpointType.MARKER);
    final var transaction = context.getTransactionContext().getCurrentTransaction();
    transaction.run(() -> syncProcessor.process(rolledBack, new MockProcessingResultBuilder()));
    transaction.rollback();
    assertThatThrownBy(
            () ->
                syncProcessor.onProcessingError(
                    new IllegalStateException("write failed"),
                    rolledBack,
                    new MockProcessingResultBuilder()))
        .isInstanceOf(RuntimeException.class);

    // when
    syncProcessor
        .process(createCommand(3L, CheckpointType.MARKER), new MockProcessingResultBuilder())
        .getPostCommitTasks()
        .forEach(PostCommitTask::flush);

    // then - the published markers match the state
    final var published = ArgumentCaptor.forClass(BackupMetadataSnapshot.class);
    verify(backupManager, times(2)).syncMetadata(published.capture());
    assertThat(published.getValue().checkpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(1L, 3L);
    assertThat(checkpointMetadataState.getAllCheckpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(1L, 3L);
  }

  @Test
  void shouldOnlyRecordMetadataOnMarkerCreationByDefault() {
    // when
    final var result =
        (MockProcessingResult)
            processor.process(createCommand(10L, CheckpointType.MARKER), resultBuilder);
    result.postCommitTasks().forEach(PostCommitTask::flush);

    // then - the marker reaches the backup manager for the next write, but is not written itself
    verify(backupManager, never()).syncMetadata(any(BackupMetadataSnapshot.class));
    verify(backupManager)
        .recordMetadata(
            argThat(
                (BackupMetadataSnapshot metadata) ->
                    metadata.checkpoints().stream()
                        .anyMatch(checkpoint -> checkpoint.checkpointId() == 10L)));
  }

  @Test
  void shouldNotSyncMetadataOnBackupCheckpointCreation() {
    // given
    final var context = createContext(executor, zeebedb);
    final var syncProcessor =
        new CheckpointRecordsProcessor(
            backupManager, context.getMeterRegistry(), true, UploadProgress.empty(), true);
    syncProcessor.setScalingInProgressSupplier(scalingInProgress::get);
    syncProcessor.setPartitionCountSupplier(dynamicPartitionCount::get);
    syncProcessor.init(context);

    // when - the backup's confirmation writes the metadata instead
    final var result =
        (MockProcessingResult)
            syncProcessor.process(
                createCommand(10L, CheckpointType.MANUAL_BACKUP),
                new MockProcessingResultBuilder());

    // then
    assertThat(result.postCommitTasks()).isEmpty();
  }

  private static MockTypedCheckpointRecord createCommand(
      final long checkpointId, final CheckpointType checkpointType) {
    final var value =
        new CheckpointRecord().setCheckpointId(checkpointId).setCheckpointType(checkpointType);
    return new MockTypedCheckpointRecord(
        checkpointId * 10, 0, CheckpointIntent.CREATE, RecordType.COMMAND, value);
  }

  @Test
  void shouldClearStateOnClearStateCommand() {
    // given — populate all state components
    state.setLatestCheckpointInfo(5L, 50L, 5000L, CheckpointType.MANUAL_BACKUP);
    state.setLatestBackupInfo(3L, 30L, 3000L, CheckpointType.SCHEDULED_BACKUP, 20L);
    checkpointMetadataState.addBackupCheckpoint(
        1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L);
    checkpointMetadataState.addBackupCheckpoint(
        3L, 300L, 3000L, CheckpointType.MANUAL_BACKUP, 200L);
    backupRangeState.startNewRange(1L);
    backupRangeState.updateRangeEnd(1L, 3L);

    final var value = new CheckpointRecord();
    final var record =
        new MockTypedCheckpointRecord(
            60, 0, CheckpointIntent.CLEAR_STATE, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then — state is cleared
    assertThat(state.getLatestCheckpointId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(checkpointMetadataState.getCheckpoint(1L)).isNull();
    assertThat(checkpointMetadataState.getCheckpoint(3L)).isNull();
    assertThat(backupRangeState.getAllRanges()).isEmpty();
    assertThat(state.getLastClearedPosition()).isEqualTo(60L);

    // then — STATE_CLEARED follow-up event is written
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.STATE_CLEARED, Event::intent)
        .returns(RecordType.EVENT, Event::type);
  }

  @Test
  void shouldScheduleSyncPostCommitTaskOnClearState() {
    // given — a processor with a backup manager
    final var value = new CheckpointRecord();
    final var record =
        new MockTypedCheckpointRecord(
            60, 0, CheckpointIntent.CLEAR_STATE, RecordType.COMMAND, value);

    // when
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then — a post-commit task is registered
    assertThat(result.postCommitTasks()).hasSize(1);

    // when — the post-commit task is executed
    result.postCommitTasks().forEach(PostCommitTask::flush);

    // then — task succeeds and sync metadata is called
    verify(backupManager).syncMetadata(any(BackupMetadataSnapshot.class));
  }

  @Test
  void shouldReplayStateClearedEvent() {
    // given — populate state before replay
    state.setLatestCheckpointInfo(10L, 100L, 10000L, CheckpointType.MANUAL_BACKUP);
    state.setLatestBackupInfo(8L, 80L, 8000L, CheckpointType.SCHEDULED_BACKUP, 70L);
    checkpointMetadataState.addBackupCheckpoint(
        8L, 80L, 8000L, CheckpointType.SCHEDULED_BACKUP, 70L);
    backupRangeState.startNewRange(8L);

    final var value = new CheckpointRecord();
    final var record =
        new MockTypedCheckpointRecord(
            110, 100, CheckpointIntent.STATE_CLEARED, RecordType.EVENT, value);

    // when
    processor.replay(record);

    // then — all state is cleared
    assertThat(state.getLatestCheckpointId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestCheckpointPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(checkpointMetadataState.getCheckpoint(8L)).isNull();
    assertThat(backupRangeState.getAllRanges()).isEmpty();
    // the leader recorded the CLEAR_STATE command position, i.e. the event's source position
    assertThat(state.getLastClearedPosition()).isEqualTo(100L);
  }

  @Test
  void shouldHealStaleUploadProgressOnInitAfterSnapshotPastStateCleared(
      @TempDir final Path progressDir) {
    // given - a snapshot past STATE_CLEARED@500 while the local file predates the clear
    state.updateLastClearedPosition(500L);
    final var staleProgress = FileUploadProgress.open(progressDir.resolve("stale"));
    staleProgress.advance(UploadedPosition.of("hist-old", 10L, 400L, true));
    // and a replica whose file already reflects the clear
    final var postClear = UploadedPosition.of("hist-new", 1L, 100L, true);
    final var currentProgress = FileUploadProgress.open(progressDir.resolve("current"));
    currentProgress.clearAt(500L);
    currentProgress.advance(postClear);

    // when
    initProcessorWith(staleProgress);
    initProcessorWith(currentProgress);

    // then - stale progress is dropped, post-clear progress is kept
    assertThat(staleProgress.current()).isEmpty();
    assertThat(staleProgress.clearedAtPosition()).isEqualTo(500L);
    assertThat(currentProgress.current()).contains(postClear);
    assertThat(currentProgress.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldNotTouchUploadProgressOnInitWhenStateWasNeverCleared(@TempDir final Path progressDir) {
    // given
    final var uploadProgress = FileUploadProgress.open(progressDir);
    final var progress = UploadedPosition.of("hist-1", 10L, 400L, true);
    uploadProgress.advance(progress);

    // when
    initProcessorWith(uploadProgress);

    // then
    assertThat(uploadProgress.current()).contains(progress);
    assertThat(uploadProgress.clearedAtPosition()).isEqualTo(-1L);
  }

  @Test
  void shouldHealStaleUploadProgressOnInitWhenStateClearedAtPositionZero(
      @TempDir final Path progressDir) {
    // given - CLEAR_STATE applied at the boundary position 0
    state.updateLastClearedPosition(0L);
    final var staleProgress = FileUploadProgress.open(progressDir);
    staleProgress.advance(UploadedPosition.of("hist-old", 1L, 1L, true));

    // when
    initProcessorWith(staleProgress);

    // then
    assertThat(staleProgress.current()).isEmpty();
    assertThat(staleProgress.clearedAtPosition()).isEqualTo(0L);
  }

  @Test
  void shouldFallbackToEventPositionWhenReplayingStateClearedWithNegativeSourcePosition() {
    // given - STATE_CLEARED without a sourceRecordPosition (-1)
    final var record =
        new MockTypedCheckpointRecord(
            110L, -1L, CheckpointIntent.STATE_CLEARED, RecordType.EVENT, new CheckpointRecord());

    // when
    processor.replay(record);

    // then
    assertThat(state.getLastClearedPosition()).isEqualTo(110L);
  }

  @Test
  void shouldUseZeroSourcePositionWhenReplayingStateClearedAtPositionZero() {
    // given - STATE_CLEARED with boundary sourceRecordPosition == 0
    final var record =
        new MockTypedCheckpointRecord(
            110L, 0L, CheckpointIntent.STATE_CLEARED, RecordType.EVENT, new CheckpointRecord());

    // when
    processor.replay(record);

    // then
    assertThat(state.getLastClearedPosition()).isEqualTo(0L);
  }

  private void initProcessorWith(final UploadProgress uploadProgress) {
    final var context = createContext(executor, zeebedb);
    final var processorWithProgress =
        new CheckpointRecordsProcessor(
            backupManager, context.getMeterRegistry(), true, uploadProgress);
    processorWithProgress.setScalingInProgressSupplier(scalingInProgress::get);
    processorWithProgress.setPartitionCountSupplier(dynamicPartitionCount::get);
    processorWithProgress.init(context);
  }

  @Test
  void shouldClearAlreadyEmptyState() {
    // given — state is already empty

    final var value = new CheckpointRecord();
    final var record =
        new MockTypedCheckpointRecord(
            60, 0, CheckpointIntent.CLEAR_STATE, RecordType.COMMAND, value);

    // when — should not throw
    final var result = (MockProcessingResult) processor.process(record, resultBuilder);

    // then — STATE_CLEARED event is still written
    assertThat(result.records())
        .singleElement()
        .returns(CheckpointIntent.STATE_CLEARED, Event::intent)
        .returns(RecordType.EVENT, Event::type);

    // state remains empty
    assertThat(state.getLatestCheckpointId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
    assertThat(state.getLatestBackupId()).isEqualTo(CheckpointState.NO_CHECKPOINT);
  }

  /** A second replica with its own state, replaying the events the leader wrote. */
  private record Follower(
      ZeebeDb db,
      CheckpointRecordsProcessor processor,
      CheckpointState state,
      DbBackupRangeState ranges,
      MeterRegistry meterRegistry)
      implements AutoCloseable {

    static Follower open(final Path directory) {
      final ZeebeDb db =
          new ZeebeRocksDbFactory<>(
                  new RocksDbConfiguration(),
                  new ConsistencyChecksSettings(true, true),
                  new AccessMetricsConfiguration(Kind.NONE),
                  SimpleMeterRegistry::new)
              .createDb(directory.toFile());
      final var context = db.createContext();
      final var processorContext =
          new RecordProcessorContextImpl(
              1,
              mock(ProcessingScheduleService.class),
              db,
              context,
              null,
              new DbKeyGenerator(1, db, context),
              StreamClock.controllable(InstantSource.system()),
              new SimpleMeterRegistry());
      final var processor =
          new CheckpointRecordsProcessor(
              mock(BackupManager.class), processorContext.getMeterRegistry(), true);
      processor.setScalingInProgressSupplier(() -> false);
      processor.setPartitionCountSupplier(() -> 3);
      processor.init(processorContext);
      return new Follower(
          db,
          processor,
          new DbCheckpointState(db, db.createContext()),
          new DbBackupRangeState(db, db.createContext()),
          processorContext.getMeterRegistry());
    }

    void replay(final Event event, final long position, final long sourcePosition) {
      processor.replay(
          new MockTypedCheckpointRecord(
              position,
              sourcePosition,
              event.intent(),
              event.type(),
              (CheckpointRecord) event.value(),
              -1,
              -1L,
              event.recordVersion()));
    }

    @Override
    public void close() throws Exception {
      db.close();
    }
  }
}
