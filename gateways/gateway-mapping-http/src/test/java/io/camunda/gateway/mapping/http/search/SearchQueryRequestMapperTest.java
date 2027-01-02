/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.search;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.gateway.protocol.model.CursorBackwardPagination;
import io.camunda.gateway.protocol.model.CursorForwardPagination;
import io.camunda.gateway.protocol.model.ProcessInstanceSearchQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SearchQueryRequestMapperTest {

  private static final String VALID_CURSOR = "WzEsInRlc3QiXQ==";

  @ParameterizedTest
  @ValueSource(strings = {"bm90IGpzb24=", "not-valid-base64!!!", "e30=", "bnVsbA==", "W10="})
  void shouldRejectUndecodableAfterCursor(final String cursor) {
    // given
    final var request =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorForwardPagination.Builder.create().after(cursor).build())
            .build();

    // when
    final var result = SearchQueryRequestMapper.toProcessInstanceQuery(request);

    // then
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft().getStatus()).isEqualTo(400);
    assertThat(result.getLeft().getDetail())
        .isEqualTo("Cannot decode pagination cursor '%s'.".formatted(cursor));
  }

  @ParameterizedTest
  @ValueSource(strings = {"bm90IGpzb24=", "not-valid-base64!!!", "e30=", "bnVsbA==", "W10="})
  void shouldRejectUndecodableBeforeCursor(final String cursor) {
    // given
    final var request =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorBackwardPagination.Builder.create().before(cursor).build())
            .build();

    // when
    final var result = SearchQueryRequestMapper.toProcessInstanceQuery(request);

    // then
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft().getStatus()).isEqualTo(400);
    assertThat(result.getLeft().getDetail())
        .isEqualTo("Cannot decode pagination cursor '%s'.".formatted(cursor));
  }

  @Test
  void shouldAcceptValidAfterCursor() {
    // given
    final var request =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorForwardPagination.Builder.create().after(VALID_CURSOR).build())
            .build();

    // when
    final var result = SearchQueryRequestMapper.toProcessInstanceQuery(request);

    // then
    assertThat(result.isRight()).isTrue();
    assertThat(result.get().page().after()).isEqualTo(VALID_CURSOR);
  }

  @Test
  void shouldAcceptValidBeforeCursor() {
    // given
    final var request =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorBackwardPagination.Builder.create().before(VALID_CURSOR).build())
            .build();

    // when
    final var result = SearchQueryRequestMapper.toProcessInstanceQuery(request);

    // then
    assertThat(result.isRight()).isTrue();
    assertThat(result.get().page().before()).isEqualTo(VALID_CURSOR);
  }

  @Test
  void shouldAllowNullAndEmptyCursors() {
    // given
    final var nullAfter =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorForwardPagination.Builder.create().after(null).build())
            .build();
    final var emptyAfter =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorForwardPagination.Builder.create().after("").build())
            .build();
    final var nullBefore =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorBackwardPagination.Builder.create().before(null).build())
            .build();
    final var emptyBefore =
        ProcessInstanceSearchQuery.Builder.create()
            .page(CursorBackwardPagination.Builder.create().before("").build())
            .build();

    // when / then
    assertThat(SearchQueryRequestMapper.toProcessInstanceQuery(nullAfter).isRight()).isTrue();
    assertThat(SearchQueryRequestMapper.toProcessInstanceQuery(emptyAfter).isRight()).isTrue();
    assertThat(SearchQueryRequestMapper.toProcessInstanceQuery(nullBefore).isRight()).isTrue();
    assertThat(SearchQueryRequestMapper.toProcessInstanceQuery(emptyBefore).isRight()).isTrue();
  }
}
