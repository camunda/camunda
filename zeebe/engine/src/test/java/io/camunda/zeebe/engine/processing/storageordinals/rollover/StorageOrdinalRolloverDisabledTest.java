/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalIntent;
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
        RecordToWrite.command().storageOrdinal(StorageOrdinalIntent.ROLLOVER_ORDINAL, marker));

    // then
    assertThat(
            RecordingExporter.storageOrdinalRecords()
                .limit(record -> record.getIntent() == StorageOrdinalIntent.ORDINAL_ROLLED_OVER))
        .extracting(record -> record.getIntent(), record -> record.getValue().getStorageOrdinal())
        .containsExactly(
            tuple(StorageOrdinalIntent.ROLLOVER_ORDINAL, 99),
            tuple(StorageOrdinalIntent.ORDINAL_ROLLED_OVER, 99));
  }
}
