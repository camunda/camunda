/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.List;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class CaseStageRecordTest {

  @Test
  void shouldRoundTripOverMsgPack() {
    // given
    final var original =
        new CaseStageRecord()
            .setCaseKey(124L)
            .setElementId("review")
            .setName("Review")
            .setState(CaseStageState.ACTIVE)
            .setStart(true)
            .setAlternative(true)
            .setNextStageIds(List.of("ship", "archive"))
            .setProcessInstanceKey(123L)
            .setProcessDefinitionKey(456L)
            .setBpmnProcessId("order-process")
            .setTenantId("tenant-1")
            .setStorageOrdinal(7);

    // when
    final var buffer = new UnsafeBuffer(new byte[original.getLength()]);
    original.write(buffer, 0);
    final var copy = new CaseStageRecord();
    copy.wrap(buffer);

    // then
    assertThat(copy.getCaseKey()).isEqualTo(124L);
    assertThat(copy.getElementId()).isEqualTo("review");
    assertThat(copy.getName()).isEqualTo("Review");
    assertThat(copy.getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(copy.isStart()).isTrue();
    assertThat(copy.isAlternative()).isTrue();
    assertThat(copy.getNextStageIds()).containsExactly("ship", "archive");
    assertThat(copy.getProcessInstanceKey()).isEqualTo(123L);
    assertThat(copy.getProcessDefinitionKey()).isEqualTo(456L);
    assertThat(copy.getBpmnProcessId()).isEqualTo("order-process");
    assertThat(copy.getTenantId()).isEqualTo("tenant-1");
    assertThat(copy.getStorageOrdinal()).isEqualTo(7);
  }

  @Test
  void shouldDefaultToANotStartedStageWithoutFlowProperties() {
    // when
    final var record = new CaseStageRecord();

    // then
    assertThat(record.getState()).isEqualTo(CaseStageState.NOT_STARTED);
    assertThat(record.getCaseKey()).isEqualTo(-1L);
    assertThat(record.getName()).isEmpty();
    assertThat(record.isStart()).isFalse();
    assertThat(record.isAlternative()).isFalse();
    assertThat(record.getNextStageIds()).isEmpty();
  }

  @Test
  void shouldReplaceNextStageIdsOnSet() {
    // given
    final var record = new CaseStageRecord().setNextStageIds(List.of("a", "b"));

    // when
    record.setNextStageIds(List.of("c"));

    // then
    assertThat(record.getNextStageIds()).containsExactly("c");
  }
}
