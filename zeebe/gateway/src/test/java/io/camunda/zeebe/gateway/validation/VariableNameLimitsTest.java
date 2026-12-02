/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.validation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class VariableNameLimitsTest {

  @Test
  void shouldLimitBytesToFitSearchEngineDocumentIds() {
    // when
    final var limits = VariableNameLimits.of(100, true);

    // then
    assertThat(limits).isEqualTo(new VariableNameLimits(100, 486));
  }

  @Test
  void shouldNotLimitBytesForOtherStorage() {
    // when
    final var limits = VariableNameLimits.of(100, false);

    // then
    assertThat(limits).isEqualTo(new VariableNameLimits(100, Integer.MAX_VALUE));
  }
}
