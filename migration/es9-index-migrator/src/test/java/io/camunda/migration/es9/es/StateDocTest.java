/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

final class StateDocTest {

  @Test
  void shouldSetTheHoldAndKeepTheRest() {
    // given
    final var doc = new StateDoc("token", "job", "failed:x", null, Map.of("idx", 1));

    // when
    final var held = doc.withHold("swap_conflict: idx changed");

    // then
    assertThat(held)
        .isEqualTo(
            new StateDoc(
                "token", "job", "failed:x", "swap_conflict: idx changed", Map.of("idx", 1)));
  }
}
