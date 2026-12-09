/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.camunda.exporter.tasks.archiver.OpenSearchArchiverRepository;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class OpensearchRepositoryTest extends AbstractRepositoryTest {
  private final ObjectMapper objectMapper =
      new ObjectMapper()
          .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
          .enable(SerializationFeature.INDENT_OUTPUT);

  @ParameterizedTest
  @MethodSource("filtersAndQueries")
  void shouldConvertFilterToQuery(final FilterByKeysQuery<?> filter, final String expectedJsonQuery)
      throws JsonProcessingException {
    // given/when
    final var query = OpenSearchArchiverRepository.toQuery(filter);

    // then
    final String json = toNormalisedJson(query.toJsonString());
    assertThat(json).isEqualTo(expectedJsonQuery);
  }

  @ParameterizedTest
  @MethodSource("filtersWithoutKeys")
  void shouldRejectFilterWithoutKeys(final FilterByKeysQuery<?> filter) {
    // when/then
    assertThatThrownBy(() -> OpenSearchArchiverRepository.toQuery(filter))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private String toNormalisedJson(final String json) throws JsonProcessingException {
    return objectMapper.writeValueAsString(objectMapper.readValue(json, Map.class));
  }
}
