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
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public final class StorageOrdinalClosingTest {

  private static final Duration ROLLOVER_INTERVAL = Duration.ofSeconds(10);

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              c -> c.setArchiverlessEnabled(true).setFixedStorageOrdinals(List.of(11, 22, 33)));

  @Test
  public void shouldCloseStorageOrdinalOnCommand() {
    // given
    final var command =
        new StorageOrdinalRecord()
            .setStorageOrdinal(77)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setCreatedAt(1000L)
            .setTransitionedAt(2000L);

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.CLOSE_ORDINAL, command));

    // then
    final var event =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_CLOSED)
            .withStorageOrdinal(77)
            .getFirst();
    assertThat(event.getKey()).isGreaterThan(0L);
    assertThat(event.getValue().getStorageOrdinal()).isEqualTo(77);
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("other");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(event.getValue().getCreatedAt()).isEqualTo(1000L);
    assertThat(event.getValue().getTransitionedAt()).isEqualTo(2000L);
  }

  @Test
  public void shouldCloseActiveStorageOrdinalThatNoStrategyManages() {
    // given
    final var active =
        new StorageOrdinalRecord()
            .setStorageOrdinal(2000)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setCreatedAt(1000L)
            .setTransitionedAt(1000L);
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, active));
    RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER)
        .withStorageOrdinal(2000)
        .getFirst();

    // when
    advanceUntilClosed(2000);

    // then
    final var event =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_CLOSED)
            .withStorageOrdinal(2000)
            .getFirst();
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("other");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(event.getValue().getClosedByStrategy()).isEmpty();

    final var command =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.CLOSE_ORDINAL)
            .withStorageOrdinal(2000)
            .getFirst();
    assertThat(command.getPosition()).isLessThan(event.getPosition());
  }

  @Test
  public void shouldNotCloseStorageOrdinalThatAStrategyManages() {
    // given
    advanceUntilRolledOver(11);
    advanceUntilRolledOver(22);

    // when
    final var marker =
        new StorageOrdinalRecord()
            .setStorageOrdinal(999)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4");
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.CLOSE_ORDINAL, marker));
    RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_CLOSED)
        .withStorageOrdinal(999)
        .getFirst();

    // then
    assertThat(closeCommandOrdinals()).containsOnly(999);
  }

  private List<Integer> closeCommandOrdinals() {
    return RecordingExporter.getRecords().stream()
        .filter(
            record ->
                record.getValueType() == ValueType.STORAGE_ORDINAL
                    && record.getIntent() == StorageOrdinalManagementIntent.CLOSE_ORDINAL)
        .map(record -> ((StorageOrdinalRecordValue) record.getValue()).getStorageOrdinal())
        .toList();
  }

  private void advanceUntilClosed(final int storageOrdinal) {
    advanceUntil(StorageOrdinalManagementIntent.ORDINAL_CLOSED, storageOrdinal);
  }

  private void advanceUntilRolledOver(final int storageOrdinal) {
    advanceUntil(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER, storageOrdinal);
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
   * Moves the clock only when each rollover and close command has its event. If the clock moves
   * while a command is not processed yet, the scheduler reads the old state and repeats the
   * command.
   */
  private void increaseTimeWhenNoCommandIsPending() {
    final boolean rolloverDone =
        countStorageOrdinalRecords(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL)
            == countStorageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER);
    final boolean closeDone =
        countStorageOrdinalRecords(StorageOrdinalManagementIntent.CLOSE_ORDINAL)
            == countStorageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_CLOSED);
    if (rolloverDone && closeDone) {
      engine.increaseTime(ROLLOVER_INTERVAL);
    }
  }

  private static long countStorageOrdinalRecords(final StorageOrdinalManagementIntent intent) {
    return RecordingExporter.getRecords().stream()
        .filter(
            record ->
                record.getValueType() == ValueType.STORAGE_ORDINAL && record.getIntent() == intent)
        .count();
  }

  private static boolean isStorageOrdinalRecord(
      final Record<?> record,
      final StorageOrdinalManagementIntent intent,
      final int storageOrdinal) {
    return record.getValueType() == ValueType.STORAGE_ORDINAL
        && record.getIntent() == intent
        && ((StorageOrdinalRecordValue) record.getValue()).getStorageOrdinal() == storageOrdinal;
  }
}
