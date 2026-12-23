/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.stream.job;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class JobActivationPropertiesImplTest {
  @Test
  void shouldKeepFetchVariablesWhenCallerReusesStringValue() {
    // given
    final var variable = new StringValue("original");
    final var properties = new JobActivationPropertiesImpl().setFetchVariables(Set.of(variable));

    // when
    variable.wrap("other");

    // then
    assertThat(properties.fetchVariables())
        .map(BufferUtil::bufferAsString)
        .containsExactly("original");
  }
}
