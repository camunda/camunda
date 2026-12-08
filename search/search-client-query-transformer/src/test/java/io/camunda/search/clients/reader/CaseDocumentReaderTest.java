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
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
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
        new CaseStageEntity(
            1234L, "intake", "Intake", true, false, CaseStageState.COMPLETED, List.of());
    final var review =
        new CaseStageEntity(
            1234L, "review", "Review", false, false, CaseStageState.ACTIVE, List.of());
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
  void shouldAttachTheStagesOfEachCaseOnSearch() {
    // given
    final var first = caseWithoutStages(1234L);
    final var second = caseWithoutStages(5678L);
    final var query = CaseQuery.of(b -> b);
    when(executor.search(
            eq(query),
            eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(new SearchQueryResult<>(7, true, List.of(first, second), "start", "end"));
    final var firstIntake =
        new CaseStageEntity(
            1234L, "intake", "Intake", true, false, CaseStageState.COMPLETED, List.of());
    final var secondIntake =
        new CaseStageEntity(
            5678L, "intake", "Intake", true, false, CaseStageState.ACTIVE, List.of());
    final var firstReview =
        new CaseStageEntity(
            1234L, "review", "Review", false, false, CaseStageState.ACTIVE, List.of());
    when(executor.search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.of(firstIntake, firstReview, secondIntake));

    // when
    final var result = reader.search(query, ResourceAccessChecks.disabled());

    // then each case carries its own stages and the rest of the page is untouched
    assertThat(result.items())
        .containsExactly(
            first.withStages(List.of(firstIntake, firstReview)),
            second.withStages(List.of(secondIntake)));
    assertThat(result.total()).isEqualTo(7);
    assertThat(result.hasMoreTotalItems()).isTrue();
    assertThat(result.startCursor()).isEqualTo("start");
    assertThat(result.endCursor()).isEqualTo("end");
  }

  @Test
  void shouldLoadTheStagesOfThePageWithOneQueryWithoutAccessChecksOnSearch() {
    // given
    final var accessChecks =
        ResourceAccessChecks.of(
            AuthorizationCheck.disabled(), TenantCheck.enabled(List.of("tenant-a")));
    final var query = CaseQuery.of(b -> b);
    when(executor.search(
            eq(query),
            eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.of(caseWithoutStages(1234L), caseWithoutStages(5678L)));
    when(executor.search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.empty());

    // when
    final var result = reader.search(query, accessChecks);

    // then
    final var stageQuery = forClass(CaseStageQuery.class);
    final var checks = forClass(ResourceAccessChecks.class);
    verify(executor)
        .search(
            stageQuery.capture(),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            checks.capture());
    assertThat(stageQuery.getValue().filter().caseKeyOperations())
        .containsExactly(Operation.in(List.of(1234L, 5678L)));
    assertThat(stageQuery.getValue().page().resultType())
        .as("the stages of a page must not be cut off")
        .isEqualTo(SearchQueryPage.SearchQueryResultType.UNLIMITED);
    assertThat(checks.getValue())
        .as("the stages are read without checks, as the cases already passed them")
        .isEqualTo(ResourceAccessChecks.disabled());
    verify(executor)
        .search(
            eq(query),
            eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class),
            eq(accessChecks));
    assertThat(result.items()).extracting(CaseEntity::stages).containsOnly(List.of());
  }

  @Test
  void shouldNotQueryStagesWhenTheSearchPageIsEmpty() {
    // given
    final var query = CaseQuery.of(b -> b);
    when(executor.search(
            eq(query),
            eq(io.camunda.webapps.schema.entities.cases.CaseEntity.class),
            any(ResourceAccessChecks.class)))
        .thenReturn(SearchQueryResult.empty());

    // when
    final var result = reader.search(query, ResourceAccessChecks.disabled());

    // then
    assertThat(result.items()).isEmpty();
    verify(executor, never())
        .search(
            any(CaseStageQuery.class),
            eq(io.camunda.webapps.schema.entities.cases.CaseStageEntity.class),
            any(ResourceAccessChecks.class));
  }

  private static CaseEntity caseWithoutStages(final long caseKey) {
    return new CaseEntity(
        caseKey, 5678L, "claimProcess", "tenant-a", null, null, CaseState.ACTIVE, List.of());
  }
}
