/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.cases;

import static io.camunda.it.rdbms.db.fixtures.CaseFixtures.createAndSaveCase;
import static io.camunda.it.rdbms.db.fixtures.CaseFixtures.createStage;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextStringId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.read.service.CaseDbReader;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.filter.CaseFilter;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.util.ObjectBuilder;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class CaseFilterIT {

  public static final int PARTITION_ID = 0;

  @TestTemplate
  public void shouldFindByCaseKey(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b);
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.caseKeys(caseModel.caseKey()));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByProcessInstanceKey(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b);
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.processInstanceKeys(caseModel.processInstanceKey()));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByProcessDefinitionId(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b);
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.processDefinitionIds(caseModel.processDefinitionId()));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByBusinessId(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var businessId = "business-" + nextStringId();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b.businessId(businessId));
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.businessIds(businessId));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByTitle(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var title = "title-" + nextStringId();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b.title(title));
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.titles(title));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByState(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var tenantId = "tenant-" + nextStringId();
    final var suspended =
        createAndSaveCase(rdbmsWriters, b -> b.tenantId(tenantId).state(CaseState.SUSPENDED));
    createAndSaveCase(rdbmsWriters, b -> b.tenantId(tenantId).state(CaseState.ACTIVE));

    final var result = search(reader, f -> f.tenantIds(tenantId).states("SUSPENDED"));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(suspended.caseKey());
  }

  @TestTemplate
  public void shouldFindByTenantId(final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b);
    createAndSaveCase(rdbmsWriters, b -> b);

    final var result = search(reader, f -> f.tenantIds(caseModel.tenantId()));

    assertThat(result.total()).isEqualTo(1);
    assertThat(result.items().getFirst().caseKey()).isEqualTo(caseModel.caseKey());
  }

  @TestTemplate
  public void shouldFindByStageElementIdOnly(final CamundaRdbmsTestApplication testApplication) {
    final var fixture = saveStageFilterFixture(testApplication);

    final var result =
        search(
            fixture.reader(),
            f -> f.tenantIds(fixture.tenantId()).stages(s -> s.elementIds("review")));

    assertThat(result.items())
        .extracting(CaseEntity::caseKey)
        .containsExactly(fixture.withReview());
  }

  @TestTemplate
  public void shouldFindByStageStateOnly(final CamundaRdbmsTestApplication testApplication) {
    final var fixture = saveStageFilterFixture(testApplication);

    final var result =
        search(
            fixture.reader(),
            f -> f.tenantIds(fixture.tenantId()).stages(s -> s.states("COMPLETED")));

    assertThat(result.items())
        .extracting(CaseEntity::caseKey)
        .containsExactly(fixture.withReview());
  }

  @TestTemplate
  public void shouldMatchStageFilterWithElementIdAndStateFromSameStage(
      final CamundaRdbmsTestApplication testApplication) {
    final var fixture = saveStageFilterFixture(testApplication);

    final var result =
        search(
            fixture.reader(),
            f ->
                f.tenantIds(fixture.tenantId())
                    .stages(s -> s.elementIds("review").states("ACTIVE")));

    assertThat(result.items())
        .extracting(CaseEntity::caseKey)
        .containsExactly(fixture.withReview());
  }

  @TestTemplate
  public void shouldNotMatchStageFilterWithElementIdAndStateFromDifferentStages(
      final CamundaRdbmsTestApplication testApplication) {
    final var fixture = saveStageFilterFixture(testApplication);

    // "review" is ACTIVE and "approve" is COMPLETED; no single stage is review + COMPLETED
    final var result =
        search(
            fixture.reader(),
            f ->
                f.tenantIds(fixture.tenantId())
                    .stages(s -> s.elementIds("review").states("COMPLETED")));

    assertThat(result.total()).isZero();
    assertThat(result.items()).isEmpty();
  }

  @TestTemplate
  public void shouldCombineTwoStageFiltersWithAnd(
      final CamundaRdbmsTestApplication testApplication) {
    final var fixture = saveStageFilterFixture(testApplication);

    final var both =
        search(
            fixture.reader(),
            f ->
                f.tenantIds(fixture.tenantId())
                    .stages(s -> s.elementIds("review").states("ACTIVE"))
                    .stages(s -> s.elementIds("approve").states("COMPLETED")));
    final var oneMissing =
        search(
            fixture.reader(),
            f ->
                f.tenantIds(fixture.tenantId())
                    .stages(s -> s.elementIds("review"))
                    .stages(s -> s.elementIds("unknown")));

    assertThat(both.items()).extracting(CaseEntity::caseKey).containsExactly(fixture.withReview());
    assertThat(oneMissing.total()).isZero();
  }

  @TestTemplate
  public void shouldCombineMaxNumberOfStageFiltersWithAnd(
      final CamundaRdbmsTestApplication testApplication) {
    // mirrors SearchQueryFilterMapper.MAX_CASE_STAGE_FILTERS
    final int maxStageFilters = 10;
    final var fixture = saveStageFilterFixture(testApplication);

    final var allMatch =
        search(
            fixture.reader(),
            f -> {
              f.tenantIds(fixture.tenantId());
              for (int i = 0; i < maxStageFilters / 2; i++) {
                f.stages(s -> s.elementIds("review").states("ACTIVE"));
                f.stages(s -> s.elementIds("approve").states("COMPLETED"));
              }
              return f;
            });
    final var oneMissing =
        search(
            fixture.reader(),
            f -> {
              f.tenantIds(fixture.tenantId());
              for (int i = 0; i < maxStageFilters - 1; i++) {
                f.stages(s -> s.elementIds("review").states("ACTIVE"));
              }
              return f.stages(s -> s.elementIds("unknown"));
            });

    assertThat(allMatch.items())
        .extracting(CaseEntity::caseKey)
        .containsExactly(fixture.withReview());
    assertThat(oneMissing.total()).isZero();
  }

  @TestTemplate
  public void shouldNeverMatchStageFilterForCaseWithoutStages(
      final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var tenantId = "tenant-" + nextStringId();
    createAndSaveCase(rdbmsWriters, b -> b.tenantId(tenantId));

    final var result =
        search(reader, f -> f.tenantIds(tenantId).stages(s -> s.states("ACTIVE", "NOT_STARTED")));

    assertThat(result.total()).isZero();
  }

  @TestTemplate
  public void shouldIgnoreStageFilterWithoutOperations(
      final CamundaRdbmsTestApplication testApplication) {
    // given a case without any stage
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var tenantId = "tenant-" + nextStringId();
    final var caseModel = createAndSaveCase(rdbmsWriters, b -> b.tenantId(tenantId));

    // when
    final var result = search(reader, f -> f.tenantIds(tenantId).stages(s -> s));

    // then the empty stage filter does not narrow the search
    assertThat(result.items()).extracting(CaseEntity::caseKey).containsExactly(caseModel.caseKey());
  }

  private static SearchQueryResult<CaseEntity> search(
      final CaseDbReader reader,
      final Function<CaseFilter.Builder, ObjectBuilder<CaseFilter>> filter) {
    return reader.search(CaseQuery.of(q -> q.filter(filter)), ResourceAccessChecks.disabled());
  }

  /**
   * Three cases in one tenant: {@code withReview} has review=ACTIVE and approve=COMPLETED, a second
   * has only draft=NOT_STARTED, and a third has no stages.
   */
  private static StageFilterFixture saveStageFilterFixture(
      final CamundaRdbmsTestApplication testApplication) {
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var reader = testApplication.getRdbmsService().getCaseReader();
    final var tenantId = "tenant-" + nextStringId();
    final CaseDbModel withReview =
        createAndSaveCase(
            rdbmsWriters,
            b -> b.tenantId(tenantId),
            createStage(0, "review", CaseStageState.ACTIVE, "approve"),
            createStage(0, "approve", CaseStageState.COMPLETED));
    createAndSaveCase(
        rdbmsWriters,
        b -> b.tenantId(tenantId),
        createStage(0, "draft", CaseStageState.NOT_STARTED));
    createAndSaveCase(rdbmsWriters, b -> b.tenantId(tenantId));
    return new StageFilterFixture(reader, tenantId, withReview.caseKey());
  }

  private record StageFilterFixture(CaseDbReader reader, String tenantId, Long withReview) {}
}
