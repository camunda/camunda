/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

final class FanoutFactoriesTest {

  @Test
  void shouldRefuseToOpenAnInboxWithoutHub() {
    // when - then
    assertThatThrownBy(() -> FanoutFactories.NOT_CONNECTED.inbox("tenant-a"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("tenant-a")
        .hasMessageContaining("camunda.hub.base-url");
  }
}
