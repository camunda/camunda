/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import org.junit.jupiter.api.Test;

final class CaseRecordTest {

  @Test
  void shouldDefaultStateToActive() {
    // when
    final var record = new CaseRecord();

    // then
    assertThat(record.getState()).isEqualTo(CaseLifecycleState.ACTIVE);
    assertThat(record.getCaseKey()).isEqualTo(-1L);
  }
}
