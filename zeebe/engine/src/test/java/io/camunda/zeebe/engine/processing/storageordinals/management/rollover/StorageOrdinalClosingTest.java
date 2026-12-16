/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterTestWatcherMode;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalManagementRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

public final class StorageOrdinalClosingTest {

  private static final Duration ROLLOVER_INTERVAL =
      FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY;

  // The engine issues the first storage ordinal at its start. Thus the recording exporter is reset
  // before the engine starts and not at the start of each test, where the reset can remove the
  // first records.
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withResetRecordingExporterTestWatcherMode(
              ResetRecordingExporterTestWatcherMode.BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST)
          .withEngineConfig(
              c -> c.setArchiverlessEnabled(true).setFixedStorageOrdinals(List.of(11, 22, 33)));

  @Test
  public void shouldRejectCloseOfStorageOrdinalThatIsNotActive() {
    // given a storage ordinal that was never active for its scope
    final var command =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(77)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setCreatedAt(1000L)
            .setTransitionedAt(2000L);

    // when
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.CLOSE, command));

    // then
    final var rejection =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSE)
            .onlyCommandRejections()
            .withStorageOrdinal(77)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo("Expected the active storage ordinal of scope '4' to be 77, but it is none");
  }

  @Test
  public void shouldCloseActiveStorageOrdinalThatNoStrategyManages() {
    // given
    final var active =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(2000)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setCreatedAt(1000L)
            .setTransitionedAt(1000L);
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, active));
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLED_OVER)
        .withStorageOrdinal(2000)
        .getFirst();

    // when
    advanceUntilClosed(2000);

    // then
    final var event =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSED)
            .withStorageOrdinal(2000)
            .getFirst();
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("other");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(event.getValue().getClosedByStrategy()).isEmpty();

    final var command =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSE)
            .withStorageOrdinal(2000)
            .getFirst();
    assertThat(command.getPosition()).isLessThan(event.getPosition());
  }

  @Test
  public void shouldNotSendCloseCommandForStorageOrdinalWithRolloverStrategy() {
    // given
    advanceUntilRolledOver(11);
    advanceUntilRolledOver(22);

    // when a marker close command goes through the engine. It is rejected, because its storage
    // ordinal is not active
    final var marker =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(999)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4");
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.CLOSE, marker));
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSE)
        .onlyCommandRejections()
        .withStorageOrdinal(999)
        .getFirst();

    // then the scheduler sent no close command for the managed storage ordinals
    assertThat(closeCommandOrdinals()).containsOnly(999);
  }

  private List<Integer> closeCommandOrdinals() {
    return RecordingExporter.getRecords().stream()
        .filter(
            record ->
                record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
                    && record.getIntent() == StorageOrdinalManagementIntent.CLOSE)
        .map(
            record -> ((StorageOrdinalManagementRecordValue) record.getValue()).getStorageOrdinal())
        .toList();
  }

  private void advanceUntilClosed(final int storageOrdinal) {
    advanceUntil(StorageOrdinalManagementIntent.CLOSED, storageOrdinal);
  }

  private void advanceUntilRolledOver(final int storageOrdinal) {
    advanceUntil(StorageOrdinalManagementIntent.ROLLED_OVER, storageOrdinal);
  }

  private void advanceUntil(final StorageOrdinalManagementIntent intent, final int storageOrdinal) {
    await("until storage ordinal " + storageOrdinal + " has the event " + intent)
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              if (RecordingExporter.getRecords().stream()
                  .anyMatch(record -> isStorageOrdinalRecord(record, intent, storageOrdinal))) {
                return true;
              }
              increaseTimeWhenNoCommandIsPending();
              return false;
            });
  }

  /**
   * Moves the clock only when each storage ordinal command is processed, which means that an event
   * or a rejection has it as its source. If the clock moves while a command is not processed yet,
   * the scheduler reads the old state and repeats the command.
   */
  private void increaseTimeWhenNoCommandIsPending() {
    final var records =
        RecordingExporter.getRecords().stream()
            .filter(record -> record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT)
            .toList();
    final var processedPositions =
        records.stream()
            .filter(record -> record.getRecordType() != RecordType.COMMAND)
            .map(Record::getSourceRecordPosition)
            .collect(Collectors.toSet());
    final boolean noCommandIsPending =
        records.stream()
            .filter(record -> record.getRecordType() == RecordType.COMMAND)
            .allMatch(record -> processedPositions.contains(record.getPosition()));
    if (noCommandIsPending) {
      engine.increaseTime(ROLLOVER_INTERVAL);
    }
  }

  private static boolean isStorageOrdinalRecord(
      final Record<?> record,
      final StorageOrdinalManagementIntent intent,
      final int storageOrdinal) {
    return record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
        && record.getIntent() == intent
        && ((StorageOrdinalManagementRecordValue) record.getValue()).getStorageOrdinal()
            == storageOrdinal;
  }
}
