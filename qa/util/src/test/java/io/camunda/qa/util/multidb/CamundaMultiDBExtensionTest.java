/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.qa.util.multidb;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class CamundaMultiDBExtensionTest {

  private static final String LONG_NAME =
      "CorrelatedMessageSubscriptionCatchEventBusinessIdSearchIT";

  @Test
  public void shouldOnlyLowercaseShortTestClassNames() {
    // given
    final var name = "ProcessSearchIT";

    // when
    final var prefix = CamundaMultiDBExtension.testPrefix(name);

    // then
    assertThat(prefix).isEqualTo("processsearchit");
  }

  @Test
  public void shouldCapLongTestClassNames() {
    // when
    final var prefix = CamundaMultiDBExtension.testPrefix(LONG_NAME);

    // then
    assertThat(prefix)
        .hasSize(32)
        .startsWith(LONG_NAME.substring(0, 24).toLowerCase())
        .matches("[a-z0-9]+");
  }

  @Test
  public void shouldKeepLongTestClassNamesWithSameStartUnique() {
    // given
    final var first = LONG_NAME + "A";
    final var second = LONG_NAME + "B";

    // when
    final var firstPrefix = CamundaMultiDBExtension.testPrefix(first);
    final var secondPrefix = CamundaMultiDBExtension.testPrefix(second);

    // then
    assertThat(firstPrefix).isNotEqualTo(secondPrefix);
  }

  @Test
  public void shouldDeriveTheSamePrefixForTheSameTestClassName() {
    // when
    final var first = CamundaMultiDBExtension.testPrefix(LONG_NAME);
    final var second = CamundaMultiDBExtension.testPrefix(LONG_NAME);

    // then
    assertThat(first).isEqualTo(second);
  }
}
