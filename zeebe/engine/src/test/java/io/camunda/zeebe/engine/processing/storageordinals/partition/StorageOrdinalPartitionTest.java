/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.partition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalPartitionIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.Rule;
import org.junit.Test;

public final class StorageOrdinalPartitionTest {

  private static final String SCOPE = "global";

  // a key from another partition, as the management partition gives it to a command
  private static final long COMMAND_KEY = Protocol.encodePartitionId(2, 4711L);

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Test
  public void shouldActivateStorageOrdinal() {
    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.ACTIVATE, record(11)));

    // then
    final var event =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATED)
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(event.getValue().getPartitionId()).isEqualTo(1);
  }

  @Test
  public void shouldCloseReplacedStorageOrdinalBeforeTheActivation() {
    // given
    activate(record(11));

    // when
    activate(record(22).setReplacedStorageOrdinal(11));

    // then
    final var closed =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSED)
            .withStorageOrdinal(11)
            .getFirst();
    final var activated =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATED)
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getPosition()).isLessThan(activated.getPosition());
    assertThat(closed.getKey()).isEqualTo(activated.getKey());
  }

  @Test
  public void shouldMoveStorageOrdinalFromAnotherScope() {
    // given the storage ordinal is active in another scope
    activate(record(22).setIssuedByStrategyScope("key:42"));

    // when it is activated in the scope of the test
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.ACTIVATE, record(22)));

    // then the other scope gives it up before it becomes active in the new scope
    final var activated =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATED)
            .withStorageOrdinal(22)
            .filter(r -> SCOPE.equals(r.getValue().getIssuedByStrategyScope()))
            .getFirst();
    final var closed =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSED)
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo("key:42");
    assertThat(closed.getPosition()).isLessThan(activated.getPosition());
  }

  @Test
  public void shouldUseKeyOfCommandForEvents() {
    // given
    activate(record(11));

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(
                StorageOrdinalPartitionIntent.ACTIVATE, record(22).setReplacedStorageOrdinal(11)));

    // then
    final var closed =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSED)
            .withStorageOrdinal(11)
            .getFirst();
    final var activated =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATED)
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(closed.getKey()).isEqualTo(COMMAND_KEY);
    assertThat(activated.getKey()).isEqualTo(COMMAND_KEY);
  }

  @Test
  public void shouldRejectActivateOfStorageOrdinalThatIsActiveAlready() {
    // given
    activate(record(11));

    // when the same command comes again
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.ACTIVATE, record(11)));

    // then
    final var rejection =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATE)
            .onlyCommandRejections()
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo(
            "Expected the active storage ordinal of scope 'global' to be none, but it is 11");
  }

  @Test
  public void shouldActivateWhenPartitionDoesNotHaveTheReplacedStorageOrdinal() {
    // when the partition has no storage ordinal, and the command names a replaced one
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(
                StorageOrdinalPartitionIntent.ACTIVATE, record(22).setReplacedStorageOrdinal(11)));

    // then the partition only activates the new one
    assertThat(
            RecordingExporter.storageOrdinalPartitionRecords()
                .limit(r -> r.getIntent() == StorageOrdinalPartitionIntent.ACTIVATED))
        .extracting(Record::getIntent)
        .containsExactly(
            StorageOrdinalPartitionIntent.ACTIVATE, StorageOrdinalPartitionIntent.ACTIVATED);
  }

  @Test
  public void shouldRejectActivateWhenScopeHasAnotherActiveStorageOrdinalThanTheReplacedOne() {
    // given
    activate(record(33));

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(
                StorageOrdinalPartitionIntent.ACTIVATE, record(22).setReplacedStorageOrdinal(11)));

    // then
    final var rejection =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATE)
            .onlyCommandRejections()
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo("Expected the active storage ordinal of scope 'global' to be 11, but it is 33");
  }

  @Test
  public void shouldRejectCloseOfStorageOrdinalThatWasReplaced() {
    // given
    activate(record(11));
    activate(record(22).setReplacedStorageOrdinal(11));

    // when a late close comes for the replaced one
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.CLOSE, record(11)));

    // then the new one is the active storage ordinal of the scope
    final var rejection =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSE)
            .onlyCommandRejections()
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo("Expected the active storage ordinal of scope 'global' to be 11, but it is 22");
  }

  @Test
  public void shouldActivateStorageOrdinalAgainAfterItWasClosed() {
    // given
    activate(record(11));
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.CLOSE, record(11)));

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.ACTIVATE, record(11)));

    // then
    assertThat(
            RecordingExporter.storageOrdinalPartitionRecords()
                .onlyEvents()
                .withStorageOrdinal(11)
                .limit(3))
        .extracting(Record::getIntent)
        .containsExactly(
            StorageOrdinalPartitionIntent.ACTIVATED,
            StorageOrdinalPartitionIntent.CLOSED,
            StorageOrdinalPartitionIntent.ACTIVATED);
  }

  @Test
  public void shouldCloseActiveStorageOrdinal() {
    // given
    activate(record(11));

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(
                StorageOrdinalPartitionIntent.CLOSE, record(11).setTransitionedAt(2000L)));

    // then
    final var event =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSED)
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(event.getValue().getTransitionedAt()).isEqualTo(2000L);
    assertThat(event.getValue().getPartitionId()).isEqualTo(1);
  }

  @Test
  public void shouldRejectCloseOfStorageOrdinalThatIsClosedAlready() {
    // given
    activate(record(11));
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.CLOSE, record(11)));
    RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSED)
        .withStorageOrdinal(11)
        .getFirst();

    // when the same command comes again
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.CLOSE, record(11)));

    // then
    final var rejection =
        RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.CLOSE)
            .onlyCommandRejections()
            .withStorageOrdinal(11)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo(
            "Expected the active storage ordinal of scope 'global' to be 11, but it is none");
  }

  private void activate(final StorageOrdinalPartitionRecord record) {
    engine.writeRecords(
        RecordToWrite.command()
            .key(COMMAND_KEY)
            .storageOrdinalPartition(StorageOrdinalPartitionIntent.ACTIVATE, record));
    RecordingExporter.storageOrdinalPartitionRecords(StorageOrdinalPartitionIntent.ACTIVATED)
        .withStorageOrdinal(record.getStorageOrdinal())
        .getFirst();
  }

  private static StorageOrdinalPartitionRecord record(final int storageOrdinal) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(1000L)
        .setIssuedByStrategyScope(SCOPE);
  }
}
