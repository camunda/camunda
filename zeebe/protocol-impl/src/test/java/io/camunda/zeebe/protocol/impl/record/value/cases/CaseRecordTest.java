/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.List;
import java.util.Map.Entry;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class CaseRecordTest {

  @Test
  void shouldRoundTripStageGraphOverMsgPack() {
    // given
    final var original =
        new CaseRecord()
            .setProcessInstanceKey(123L)
            .setProcessDefinitionKey(456L)
            .setBpmnProcessId("order-process")
            .addStage("review", "Review", CaseStageState.ACTIVE, true, false, List.of("ship"))
            .addStage("ship", "Ship", CaseStageState.NOT_STARTED, false, true, List.of());

    // when
    final var buffer = new UnsafeBuffer(new byte[original.getLength()]);
    original.write(buffer, 0);
    final var copy = new CaseRecord();
    copy.wrap(buffer);

    // then
    assertThat(copy.getStages()).containsOnlyKeys("review", "ship");
    assertThat(copy.getStages().entrySet())
        .extracting(
            Entry::getKey,
            entry -> entry.getValue().getName(),
            entry -> entry.getValue().getState(),
            entry -> entry.getValue().isStart(),
            entry -> entry.getValue().isAlternative(),
            entry -> entry.getValue().getNextStageIds())
        .containsExactly(
            tuple("review", "Review", CaseStageState.ACTIVE, true, false, List.of("ship")),
            tuple("ship", "Ship", CaseStageState.NOT_STARTED, false, true, List.of()));
  }

  @Test
  void shouldReturnNoStagesByDefault() {
    // when
    final var record = new CaseRecord();

    // then
    assertThat(record.getStages()).isEmpty();
  }

  @Test
  void shouldKeepInsertionOrderOfStages() {
    // given
    final var record = new CaseRecord();

    // when
    record
        .addStage("c", "C", CaseStageState.NOT_STARTED)
        .addStage("a", "A", CaseStageState.NOT_STARTED)
        .addStage("b", "B", CaseStageState.NOT_STARTED);

    // then
    assertThat(record.getStages()).containsOnlyKeys("c", "a", "b");
    assertThat(record.getStages().keySet()).containsExactly("c", "a", "b");
  }

  @Test
  void shouldReplaceStageWithSameElementId() {
    // given
    final var record =
        new CaseRecord()
            .addStage("review", "Review", CaseStageState.NOT_STARTED)
            .addStage("ship", "Ship", CaseStageState.NOT_STARTED);

    // when
    record.addStage("review", "Review", CaseStageState.ACTIVE, false, true, List.of("ship"));

    // then
    assertThat(record.getStages().keySet()).containsExactly("review", "ship");
    assertThat(record.getStages().get("review"))
        .satisfies(
            stage -> {
              assertThat(stage.getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage.isAlternative()).isTrue();
              assertThat(stage.getNextStageIds()).containsExactly("ship");
            });
  }

  @Test
  void shouldDefaultStateToActive() {
    // when
    final var record = new CaseRecord();

    // then
    assertThat(record.getState()).isEqualTo(CaseLifecycleState.ACTIVE);
    assertThat(record.getCaseKey()).isEqualTo(-1L);
  }

  @Test
  void shouldCarryStageName() {
    // given
    final var record = new CaseRecord();

    // when
    record.addStage("stage-a", "Stage A", CaseStageState.NOT_STARTED);

    // then
    assertThat(record.getStages())
        .containsOnlyKeys("stage-a")
        .hasEntrySatisfying(
            "stage-a",
            stage -> {
              assertThat(stage.getName()).isEqualTo("Stage A");
              assertThat(stage.getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
  }
}
