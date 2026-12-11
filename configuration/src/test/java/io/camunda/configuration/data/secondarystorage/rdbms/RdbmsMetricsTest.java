/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.secondarystorage.rdbms;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class RdbmsMetricsTest {

  @Test
  void shouldDisableTableRowCountMetricByDefault() {
    // given
    final var metrics = new RdbmsMetrics();

    // then
    assertThat(metrics.isTableRowCountEnabled()).isFalse();
  }

  @Test
  void shouldEnableTableRowCountMetricWhenConfigured() {
    // given
    final var source = new MapConfigurationPropertySource();
    source.put("metrics.table-row-count-enabled", "true");

    // when
    final var metrics = new Binder(source).bindOrCreate("metrics", RdbmsMetrics.class);

    // then
    assertThat(metrics.isTableRowCountEnabled()).isTrue();
  }
}
