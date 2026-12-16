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

public final class StorageOrdinalRolloverTest {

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
  public void shouldRollOverStorageOrdinalOnCommand() {
    // given a first storage ordinal for a scope that the scheduler does not issue for, so that the
    // scope has no active storage ordinal
    final var command =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(77)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setCreatedAt(1000L)
            .setTransitionedAt(2000L);

    // when
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, command));

    // then
    final var event =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(77)
            .getFirst();
    assertThat(event.getKey()).isGreaterThan(0L);
    assertThat(event.getValue().getStorageOrdinal()).isEqualTo(77);
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("other");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(event.getValue().getReplacedStorageOrdinal()).isEqualTo(-1);
    assertThat(event.getValue().getCreatedAt()).isEqualTo(1000L);
    assertThat(event.getValue().getTransitionedAt()).isEqualTo(2000L);
  }

  @Test
  public void shouldCloseReplacedStorageOrdinalInTheSameStepAsTheRollover() {
    // given
    advanceUntilRolledOver(11);

    // when
    advanceUntilRolledOver(22);

    // then the one command gives the close of 11 first, and then the rollover to 22
    final var command =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLOVER)
            .withStorageOrdinal(22)
            .getFirst();
    final var closed =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSED)
            .withStorageOrdinal(11)
            .getFirst();
    final var rolledOver =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(22)
            .getFirst();

    assertThat(command.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getSourceRecordPosition()).isEqualTo(command.getPosition());
    assertThat(rolledOver.getSourceRecordPosition()).isEqualTo(command.getPosition());
    assertThat(closed.getPosition()).isLessThan(rolledOver.getPosition());
    assertThat(closed.getKey()).isEqualTo(rolledOver.getKey());
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("fixed");
    assertThat(rolledOver.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(rolledOver.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
  }

  @Test
  public void shouldRejectRolloverThatReplacesAStorageOrdinalThatIsNotActive() {
    // given
    advanceUntilRolledOver(11);
    final var staleCommand =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(55)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(99);

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, staleCommand));

    // then
    final var rejection =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLOVER)
            .onlyCommandRejections()
            .withStorageOrdinal(55)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo("Expected the active storage ordinal of scope 'global' to be 99, but it is 11");
  }

  @Test
  public void shouldReplaceActiveStorageOrdinalThatNoStrategyManagesInOneStep() {
    // given an active storage ordinal in the global scope that the fixed strategy does not manage,
    // because another strategy issued it and it is outside the reserved range
    advanceUntilRolledOver(11);
    final var unmanaged =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(2001)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(11);
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, unmanaged));
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLED_OVER)
        .withStorageOrdinal(2001)
        .getFirst();

    // when the scheduler runs again
    advanceUntilRolledOverTimes(11, 2);

    // then the first storage ordinal of the fixed strategy replaces it in one step, and no close
    // command is sent
    final var rolledOver =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .filter(record -> record.getValue().getReplacedStorageOrdinal() == 2001)
            .getFirst();
    final var closed =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSED)
            .withStorageOrdinal(2001)
            .getFirst();

    assertThat(rolledOver.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(rolledOver.getValue().getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(closed.getSourceRecordPosition()).isEqualTo(rolledOver.getSourceRecordPosition());
    assertThat(closed.getPosition()).isLessThan(rolledOver.getPosition());
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("fixed");
    assertThat(countStorageOrdinalRecords(StorageOrdinalManagementIntent.CLOSE)).isZero();
  }

  @Test
  public void shouldTakeStorageOrdinalFromAnotherScopeInTheSameStepAsTheRollover() {
    // given the first storage ordinal of the pool, which the engine issues at its start, and the
    // second one of the pool, which is active in another scope
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLED_OVER)
        .withStorageOrdinal(11)
        .getFirst();
    final var activeInOtherScope =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(22)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4");
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, activeInOtherScope));
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLED_OVER)
        .withStorageOrdinal(22)
        .getFirst();

    // when the pool issues its second storage ordinal
    advanceUntilRolledOverTimes(22, 2);

    // then the one command closes 22 in the other scope first, and then makes it active in the
    // global scope
    final var rolledOver =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(22)
            .filter(record -> record.getValue().getIssuedByStrategyScope().equals("global"))
            .getFirst();
    final var closed =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSED)
            .withStorageOrdinal(22)
            .getFirst();

    assertThat(rolledOver.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("fixed");
    assertThat(closed.getKey()).isEqualTo(rolledOver.getKey());
    assertThat(closed.getSourceRecordPosition()).isEqualTo(rolledOver.getSourceRecordPosition());
    assertThat(closed.getPosition()).isLessThan(rolledOver.getPosition());

    // and the other scope has no active storage ordinal anymore. The scheduler sent a close command
    // for it in the same run, and that command is now stale
    final var rejection =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.CLOSE)
            .onlyCommandRejections()
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(rejection.getRejectionReason())
        .isEqualTo("Expected the active storage ordinal of scope '4' to be 22, but it is none");
  }

  @Test
  public void shouldIssueStorageOrdinalOnSchedule() {
    // when
    advanceUntilRolledOver(11);

    // then
    final var event =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .getFirst();
    assertThat(event.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("global");

    final var command =
        RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLOVER)
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(command.getPosition()).isLessThan(event.getPosition());
  }

  @Test
  public void shouldIssueNextStorageOrdinalOnNextSchedule() {
    // given
    advanceUntilRolledOver(11);

    // when
    advanceUntilRolledOver(22);

    // then
    final var event =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("fixed");
  }

  @Test
  public void shouldStartAgainFromFirstStorageOrdinalAfterTheLast() {
    // given
    advanceUntilRolledOver(11);
    advanceUntilRolledOver(22);
    advanceUntilRolledOver(33);

    // when
    advanceUntilRolledOverTimes(11, 2);

    // then
    assertThat(rolledOverStorageOrdinals()).containsExactly(11, 22, 33, 11);
  }

  @Test
  public void shouldKeepCreationTimeWhenStorageOrdinalIsIssuedAgain() {
    // given
    advanceUntilRolledOver(11);
    advanceUntilRolledOver(22);
    advanceUntilRolledOver(33);

    // when the pool issues the first storage ordinal again
    advanceUntilRolledOverTimes(11, 2);

    // then the second use keeps the creation time of the first use, and has its own values for
    // the activation
    final var events =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(11)
            .limit(2)
            .toList();
    final var firstUse = events.get(0).getValue();
    final var secondUse = events.get(1).getValue();

    assertThat(secondUse.getCreatedAt()).isEqualTo(firstUse.getCreatedAt());
    assertThat(secondUse.getTransitionedAt()).isGreaterThan(firstUse.getTransitionedAt());
    assertThat(secondUse.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(secondUse.getReplacedStorageOrdinal()).isEqualTo(33);
    assertThat(secondUse.getClosedByStrategy()).isEmpty();
  }

  @Test
  public void shouldContinueWithNextStorageOrdinalAfterRestart() {
    // given
    advanceUntilRolledOver(11);
    final long positionBeforeRestart =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(11)
            .getFirst()
            .getPosition();

    // when
    engine.stop();
    engine.start();
    advanceUntilRolledOver(22);

    // then only the events after the restart count, because the exporter exports the records from
    // before the restart again
    assertThat(rolledOverStorageOrdinalsAfter(positionBeforeRestart)).containsExactly(22);
  }

  @Test
  public void shouldNotRollOverAfterRestartWhenStorageOrdinalIsNotDue() {
    // given the first storage ordinal, which the engine issues at its start. The clock does not
    // move, so the storage ordinal is not due
    final long positionBeforeRestart =
        RecordingExporter.storageOrdinalManagementRecords(
                StorageOrdinalManagementIntent.ROLLED_OVER)
            .withStorageOrdinal(11)
            .getFirst()
            .getPosition();

    // when the engine restarts, and a marker close command goes through it. The marker is
    // rejected, because its storage ordinal is not active
    engine.stop();
    engine.start();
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

    // then the run of the scheduler after the restart sent no rollover command, because a restart
    // alone does not make a storage ordinal due
    assertThat(
            RecordingExporter.getRecords().stream()
                .filter(
                    record ->
                        record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
                            && record.getIntent() == StorageOrdinalManagementIntent.ROLLOVER
                            && record.getPosition() > positionBeforeRestart))
        .isEmpty();
  }

  private List<Integer> rolledOverStorageOrdinals() {
    return rolledOverStorageOrdinalsAfter(-1L);
  }

  private List<Integer> rolledOverStorageOrdinalsAfter(final long position) {
    return RecordingExporter.getRecords().stream()
        .filter(
            record ->
                record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
                    && record.getIntent() == StorageOrdinalManagementIntent.ROLLED_OVER
                    && record.getPosition() > position)
        .map(
            record -> ((StorageOrdinalManagementRecordValue) record.getValue()).getStorageOrdinal())
        .toList();
  }

  private void advanceUntilRolledOverTimes(final int storageOrdinal, final int times) {
    await("until storage ordinal " + storageOrdinal + " is rolled over " + times + " times")
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              final long count =
                  rolledOverStorageOrdinals().stream()
                      .filter(ordinal -> ordinal == storageOrdinal)
                      .count();
              if (count >= times) {
                return true;
              }
              increaseTimeWhenNoRolloverIsPending();
              return false;
            });
  }

  private void advanceUntilRolledOver(final int storageOrdinal) {
    await("until storage ordinal " + storageOrdinal + " is rolled over")
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              if (RecordingExporter.getRecords().stream()
                  .anyMatch(record -> isRolledOver(record, storageOrdinal))) {
                return true;
              }
              increaseTimeWhenNoRolloverIsPending();
              return false;
            });
  }

  /**
   * Moves the clock only when each storage ordinal command is processed, which means that an event
   * or a rejection has it as its source. If the clock moves while a command is not processed yet,
   * the scheduler reads the old state and issues the same storage ordinal again.
   */
  private void increaseTimeWhenNoRolloverIsPending() {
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

  private static long countStorageOrdinalRecords(final StorageOrdinalManagementIntent intent) {
    return RecordingExporter.getRecords().stream()
        .filter(
            record ->
                record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
                    && record.getIntent() == intent)
        .count();
  }

  private static boolean isRolledOver(final Record<?> record, final int storageOrdinal) {
    return record.getValueType() == ValueType.STORAGE_ORDINAL_MANAGEMENT
        && record.getIntent() == StorageOrdinalManagementIntent.ROLLED_OVER
        && ((StorageOrdinalManagementRecordValue) record.getValue()).getStorageOrdinal()
            == storageOrdinal;
  }
}
