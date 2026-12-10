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

public final class StorageOrdinalRolloverTest {

  private static final Duration ROLLOVER_INTERVAL = Duration.ofSeconds(10);

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              c -> c.setArchiverlessEnabled(true).setFixedStorageOrdinals(List.of(11, 22, 33)));

  @Test
  public void shouldRollOverStorageOrdinalOnCommand() {
    // given
    final var command =
        new StorageOrdinalRecord()
            .setStorageOrdinal(77)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setCreatedAt(1000L)
            .setTransitionedAt(2000L);

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, command));

    // then
    final var event =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER)
            .withStorageOrdinal(77)
            .getFirst();
    assertThat(event.getKey()).isGreaterThan(0L);
    assertThat(event.getValue().getStorageOrdinal()).isEqualTo(77);
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(event.getValue().getCreatedAt()).isEqualTo(1000L);
    assertThat(event.getValue().getTransitionedAt()).isEqualTo(2000L);
  }

  @Test
  public void shouldIssueStorageOrdinalOnSchedule() {
    // when
    advanceUntilRolledOver(11);

    // then
    final var event =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER)
            .getFirst();
    assertThat(event.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(event.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(event.getValue().getIssuedByStrategyScope()).isEqualTo("global");

    final var command =
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL)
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
        RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER)
            .withStorageOrdinal(22)
            .getFirst();
    assertThat(event.getValue().getIssuedByStrategy()).isEqualTo("fixed");
  }

  private void advanceUntilRolledOver(final int storageOrdinal) {
    await("until storage ordinal " + storageOrdinal + " is rolled over")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              engine.increaseTime(ROLLOVER_INTERVAL);
              assertThat(RecordingExporter.getRecords())
                  .anyMatch(record -> isRolledOver(record, storageOrdinal));
            });
  }

  private static boolean isRolledOver(final Record<?> record, final int storageOrdinal) {
    return record.getValueType() == ValueType.STORAGE_ORDINAL
        && record.getIntent() == StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER
        && ((StorageOrdinalRecordValue) record.getValue()).getStorageOrdinal() == storageOrdinal;
  }
}
