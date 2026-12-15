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
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public final class StorageOrdinalRolloverDisabledTest {

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              c -> c.setArchiverlessEnabled(false).setFixedStorageOrdinals(List.of(11, 22, 33)));

  @Test
  public void shouldNotIssueStorageOrdinalWhenArchiverlessIsDisabled() {
    // given
    engine.increaseTime(Duration.ofMinutes(1));
    final var marker =
        new StorageOrdinalRecord()
            .setStorageOrdinal(99)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, marker));

    // then
    assertThat(
            RecordingExporter.storageOrdinalRecords()
                .limit(
                    record ->
                        record.getIntent() == StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER))
        .extracting(record -> record.getIntent(), record -> record.getValue().getStorageOrdinal())
        .containsExactly(
            tuple(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, 99),
            tuple(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER, 99));
  }

  @Test
  public void shouldNotRollOverExistingStorageOrdinalAfterRestartWhenArchiverlessIsDisabled() {
    // given a storage ordinal in the state that is due, although archiverless is disabled
    final var existing =
        new StorageOrdinalRecord()
            .setStorageOrdinal(99)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, existing));
    RecordingExporter.storageOrdinalRecords(StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER)
        .withStorageOrdinal(99)
        .getFirst();
    engine.stop();
    engine.start();
    engine.increaseTime(Duration.ofMinutes(1));

    // when a marker command goes through the restarted engine
    final var marker =
        new StorageOrdinalRecord()
            .setStorageOrdinal(98)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(99);
    engine.writeRecords(
        RecordToWrite.command()
            .storageOrdinal(StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, marker));

    // then no storage ordinal other than the two written ones is rolled over
    assertThat(
            RecordingExporter.storageOrdinalRecords()
                .limit(
                    record ->
                        record.getIntent() == StorageOrdinalManagementIntent.ORDINAL_ROLLED_OVER
                            && record.getValue().getStorageOrdinal() == 98))
        .extracting(record -> record.getValue().getStorageOrdinal())
        .containsOnly(99, 98);
  }
}
