/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.SearchClientBasedQueryExecutor;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.filter.Operation;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.CaseStageQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.List;
import org.junit.jupiter.api.Test;

class CaseDocumentReaderTest {

  private final SearchClientBasedQueryExecutor executor =
      mock(SearchClientBasedQueryExecutor.class);
  private final CaseDocumentReader reader =
      new CaseDocumentReader(executor, mock(IndexDescriptor.class));

  @Test
  void shouldComposeTheCaseAndItsStagesOnGetByKey() {
    // given
    final var caseEntity =
        new CaseEntity(
            1234L, 5678L, "claimProcess", "tenant-a", null, null, CaseState.ACTIVE, List.of());
    final var intake =
        new CaseStageEntity("intake", "Intake", true, false, CaseStageState.COMPLETED, List.of());
    final var review =
        new CaseStageEntity("review", "Review", false, false, CaseStageState.ACTIVE, List.of());
    when(executor.getByQuery(
            any(CaseQuery.class), eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class)))
        .thenReturn(caseEntity);
    when(executor.search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.of(intake, review));

    // when
    final var result = reader.getByKey(1234L, ResourceAccessChecks.disabled());

    // then
    assertThat(result)
        .isEqualTo(
            new CaseEntity(
                1234L,
                5678L,
                "claimProcess",
                "tenant-a",
                null,
                null,
                CaseState.ACTIVE,
                List.of(intake, review)));
  }

  @Test
  void shouldReadAllStagesOfTheCaseWithoutAccessChecksOnGetByKey() {
    // given
    final var caseEntity =
        new CaseEntity(
            1234L, 5678L, "claimProcess", "tenant-a", null, null, CaseState.ACTIVE, List.of());
    when(executor.getByQuery(
            any(CaseQuery.class), eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class)))
        .thenReturn(caseEntity);
    when(executor.search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.empty());

    // when
    reader.getByKey(1234L, ResourceAccessChecks.disabled());

    // then the case is fetched by its key, and so are all of its stages, which the access to the
    // case already covers
    final var caseQuery = forClass(CaseQuery.class);
    verify(executor)
        .getByQuery(
            caseQuery.capture(), eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class));
    assertThat(caseQuery.getValue().filter().caseKeyOperations())
        .containsExactly(Operation.eq(1234L));

    final var stageQuery = forClass(CaseStageQuery.class);
    final var checks = forClass(ResourceAccessChecks.class);
    verify(executor)
        .search(
            stageQuery.capture(),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            checks.capture());
    assertThat(stageQuery.getValue().filter().caseKeyOperations())
        .containsExactly(Operation.eq(1234L));
    assertThat(stageQuery.getValue().page().resultType())
        .as("a case has no more stages than fit a page, but the result must not cut any")
        .isEqualTo(SearchQueryPage.SearchQueryResultType.UNLIMITED);
    assertThat(checks.getValue()).isEqualTo(ResourceAccessChecks.disabled());
  }

  @Test
  void shouldReturnNullAndNotReadStagesWhenTheCaseDoesNotExist() {
    // given
    when(executor.getByQuery(
            any(CaseQuery.class), eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class)))
        .thenReturn(null);

    // when
    final var result = reader.getByKey(1234L, ResourceAccessChecks.disabled());

    // then
    assertThat(result).isNull();
    verify(executor, never())
        .search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class));
  }

  @Test
  void shouldSearchTheCasesWithoutStages() {
    // given
    final var caseEntity =
        new CaseEntity(
            1234L, 5678L, "claimProcess", "tenant-a", null, null, CaseState.ACTIVE, List.of());
    final var query = CaseQuery.of(b -> b);
    when(executor.search(
            eq(query),
            eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.of(caseEntity));

    // when
    final var result = reader.search(query, ResourceAccessChecks.disabled());

    // then
    assertThat(result.items()).containsExactly(caseEntity);
  }
}
