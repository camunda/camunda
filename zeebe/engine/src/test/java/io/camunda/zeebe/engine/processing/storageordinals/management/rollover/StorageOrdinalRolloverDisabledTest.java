/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterTestWatcherMode;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public final class StorageOrdinalRolloverDisabledTest {

  // If the engine issues a storage ordinal at its start, the tests must see it. Thus the recording
  // exporter is reset before the engine starts and not at the start of each test, where the reset
  // can remove the first records.
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withResetRecordingExporterTestWatcherMode(
              ResetRecordingExporterTestWatcherMode.BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST)
          .withEngineConfig(
              c -> c.setArchiverlessEnabled(false).setFixedStorageOrdinals(List.of(11, 22, 33)));

  @Test
  public void shouldNotIssueStorageOrdinalWhenArchiverlessIsDisabled() {
    // given
    engine.increaseTime(Duration.ofMinutes(1));
    final var marker =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(99)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");

    // when
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, marker));

    // then
    assertThat(
            RecordingExporter.storageOrdinalManagementRecords()
                .limit(record -> record.getIntent() == StorageOrdinalManagementIntent.ROLLED_OVER))
        .extracting(record -> record.getIntent(), record -> record.getValue().getStorageOrdinal())
        .containsExactly(
            tuple(StorageOrdinalManagementIntent.ROLLOVER, 99),
            tuple(StorageOrdinalManagementIntent.ROLLED_OVER, 99));
  }

  @Test
  public void shouldNotRollOverExistingStorageOrdinalAfterRestartWhenArchiverlessIsDisabled() {
    // given a storage ordinal in the state that is due, although archiverless is disabled
    final var existing =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(99)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, existing));
    RecordingExporter.storageOrdinalManagementRecords(StorageOrdinalManagementIntent.ROLLED_OVER)
        .withStorageOrdinal(99)
        .getFirst();
    engine.stop();
    engine.start();
    engine.increaseTime(FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.plusMinutes(1));

    // when a marker command goes through the restarted engine
    final var marker =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(98)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(99);
    engine.writeRecords(
        RecordToWrite.command().storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER, marker));

    // then no storage ordinal other than the two written ones is rolled over
    assertThat(
            RecordingExporter.storageOrdinalManagementRecords()
                .limit(
                    record ->
                        record.getIntent() == StorageOrdinalManagementIntent.ROLLED_OVER
                            && record.getValue().getStorageOrdinal() == 98))
        .extracting(record -> record.getValue().getStorageOrdinal())
        .containsOnly(99, 98);
  }
}
