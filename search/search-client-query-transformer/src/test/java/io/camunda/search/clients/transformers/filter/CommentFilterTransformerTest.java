/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.clients.query.SearchBoolQuery;
import io.camunda.search.clients.query.SearchMatchNoneQuery;
import io.camunda.search.clients.query.SearchTermQuery;
import io.camunda.search.clients.query.SearchTermsQuery;
import io.camunda.search.clients.types.TypedValue;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.Operation;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import io.camunda.webapps.schema.descriptors.template.CommentTemplate;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class CommentFilterTransformerTest extends AbstractTransformerTest {

  @Test
  void shouldQueryByCommentKey() {
    // given
    final var filter = FilterBuilders.comment(f -> f.commentKeys(100L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.KEY);
              assertThat(t.value().longValue()).isEqualTo(100L);
            });
  }

  @Test
  void shouldQueryByProcessInstanceKey() {
    // given
    final var filter = FilterBuilders.comment(f -> f.processInstanceKeys(200L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.PROCESS_INSTANCE_KEY);
              assertThat(t.value().longValue()).isEqualTo(200L);
            });
  }

  @Test
  void shouldQueryByCreatorId() {
    // given
    final var filter = FilterBuilders.comment(f -> f.creatorIds("demo"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.CREATOR_ID);
              assertThat(t.value().stringValue()).isEqualTo("demo");
            });
  }

  @Test
  void shouldQueryByCreationDate() {
    // given
    final var date = OffsetDateTime.parse("2024-06-01T00:00:00Z");
    final var filter = FilterBuilders.comment(f -> f.creationDateOperations(Operation.eq(date)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.CREATION_DATE);
              assertThat(t.value().stringValue()).contains("2024-06-01");
            });
  }

  @Test
  void shouldQueryByAllFields() {
    // given
    final var filter =
        FilterBuilders.comment(
            f ->
                f.commentKeys(1L)
                    .processInstanceKeys(2L)
                    .creatorIds("demo")
                    .creationDateOperations(
                        Operation.gt(OffsetDateTime.parse("2024-06-01T00:00:00Z"))));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(SearchBoolQuery.class, b -> assertThat(b.must()).hasSize(4));
  }

  @Test
  void shouldApplyAuthorizationCheckOnBpmnProcessId() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a -> a.processDefinition().readProcessInstance().resourceIds(List.of("p1", "p2")));
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.enabled(authorization), TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.comment(b -> b), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchTermsQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.BPMN_PROCESS_ID);
              assertThat(t.values().stream().map(TypedValue::stringValue).toList())
                  .containsExactlyInAnyOrder("p1", "p2");
            });
  }

  @Test
  void shouldMatchNoneWhenNoResourceIdsAuthorized() {
    // given
    final var authorization =
        RequiredAuthorization.of(a -> a.processDefinition().readProcessInstance());
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.enabled(authorization), TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.comment(b -> b), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption()).isInstanceOf(SearchMatchNoneQuery.class);
  }

  @Test
  void shouldApplyTenantCheck() {
    // given
    final var resourceAccessChecks =
        ResourceAccessChecks.of(
            AuthorizationCheck.disabled(), TenantCheck.enabled(List.of("a", "b")));

    // when
    final var searchQuery = transformQuery(FilterBuilders.comment(b -> b), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchTermsQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(CommentTemplate.TENANT_ID);
              assertThat(t.values().stream().map(TypedValue::stringValue).toList())
                  .containsExactlyInAnyOrder("a", "b");
            });
  }
}
