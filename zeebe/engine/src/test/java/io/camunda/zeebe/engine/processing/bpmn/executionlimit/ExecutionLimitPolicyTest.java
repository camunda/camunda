/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static io.camunda.zeebe.engine.processing.bpmn.executionlimit.ExecutionLimitPolicy.Breach.BLOCKED;
import static io.camunda.zeebe.engine.processing.bpmn.executionlimit.ExecutionLimitPolicy.Breach.LIMIT;
import static io.camunda.zeebe.engine.processing.bpmn.executionlimit.ExecutionLimitPolicy.Breach.RETRY_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.executionlimit.ActivationCount;
import org.junit.jupiter.api.Test;

class ExecutionLimitPolicyTest {

  @Test
  void shouldBreachOnlyAboveTheLimitAndBlockUntilTheIncidentIsResolved() {
    // given
    final var limits = new ExecutionLimits(3, 2);

    // when / then
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(3, 0, 0), limits)).isEmpty();
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(4, 0, 0), limits)).contains(LIMIT);
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(5, 4, 1), limits)).contains(BLOCKED);
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(1, 0, 1), limits)).contains(BLOCKED);
  }

  @Test
  void shouldIncludeTheResumedActivationInTheRetryAllowance() {
    // given the fourth activation raised an incident and was resumed
    final var limits = new ExecutionLimits(3, 2);

    // when / then
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(5, 4, 0), limits)).isEmpty();
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(6, 4, 0), limits))
        .contains(RETRY_LIMIT);
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(5, 4, 0), new ExecutionLimits(3, 1)))
        .contains(RETRY_LIMIT);
  }

  @Test
  void shouldAdmitNewActivationsWithAnUnlimitedRetryAllowance() {
    // given
    final var limits = new ExecutionLimits(3, Long.MAX_VALUE);

    // when / then
    assertThat(ExecutionLimitPolicy.check(new ActivationCount(Long.MAX_VALUE, 4, 0), limits))
        .isEmpty();
  }
}
