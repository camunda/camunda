/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.util;

import static io.camunda.exporter.utils.QueryJsonUtils.toNormalisedJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration.ProcessInstanceRetentionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ElasticsearchRepositoryTest extends AbstractRepositoryTest {

  @ParameterizedTest
  @MethodSource("filtersAndQueries")
  void shouldConvertFilterToQuery(
      final FilterByKeysQuery<?> filter, final String expectedJsonQuery) {
    // given/when
    final var query = ElasticsearchRepository.toQuery(filter);

    // then
    final String json = toNormalisedJson(query);
    assertThat(json).isEqualTo(expectedJsonQuery);
  }

  @ParameterizedTest
  @MethodSource("filtersWithoutKeys")
  void shouldRejectFilterWithoutKeys(final FilterByKeysQuery<?> filter) {
    // when/then
    assertThatThrownBy(() -> ElasticsearchRepository.toQuery(filter))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @MethodSource("completedProcessInstances")
  void shouldCreateQueryToFindCompletedProcessInstances(
      final String endDateTimePoint,
      final int partitionId,
      final ProcessInstanceRetentionMode retentionMode,
      final String expectedJsonQuery) {
    // given/when
    final var query =
        ElasticsearchRepository.finishedProcessInstancesQuery(
            endDateTimePoint, partitionId, retentionMode);

    // then
    final String json = toNormalisedJson(query);
    assertThat(json).isEqualTo(expectedJsonQuery);
  }
}
