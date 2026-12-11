/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.cases;

import static io.camunda.it.rdbms.db.fixtures.CaseFixtures.createAndSaveCase;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextStringId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.RdbmsService;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.sort.CaseSort;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.util.ObjectBuilder;
import java.util.Comparator;
import java.util.Random;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class CaseSortIT {

  public static final int PARTITION_ID = 0;

  @TestTemplate
  public void shouldSortByCaseKeyAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.caseKey().asc(),
        Comparator.comparing(CaseEntity::caseKey));
  }

  @TestTemplate
  public void shouldSortByCaseKeyDesc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.caseKey().desc(),
        Comparator.comparing(CaseEntity::caseKey).reversed());
  }

  @TestTemplate
  public void shouldSortByProcessInstanceKeyAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.processInstanceKey().asc(),
        Comparator.comparing(CaseEntity::processInstanceKey));
  }

  @TestTemplate
  public void shouldSortByProcessInstanceKeyDesc(
      final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.processInstanceKey().desc(),
        Comparator.comparing(CaseEntity::processInstanceKey).reversed());
  }

  @TestTemplate
  public void shouldSortByProcessDefinitionIdAsc(
      final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.processDefinitionId().asc(),
        Comparator.comparing(CaseEntity::processDefinitionId));
  }

  @TestTemplate
  public void shouldSortByProcessDefinitionIdDesc(
      final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.processDefinitionId().desc(),
        Comparator.comparing(CaseEntity::processDefinitionId).reversed());
  }

  @TestTemplate
  public void shouldSortByBusinessIdAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.businessId().asc(),
        Comparator.comparing(CaseEntity::businessId));
  }

  @TestTemplate
  public void shouldSortByBusinessIdDesc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.businessId().desc(),
        Comparator.comparing(CaseEntity::businessId).reversed());
  }

  @TestTemplate
  public void shouldSortByTitleAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.title().asc(),
        Comparator.comparing(CaseEntity::title));
  }

  @TestTemplate
  public void shouldSortByTitleDesc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.title().desc(),
        Comparator.comparing(CaseEntity::title).reversed());
  }

  @TestTemplate
  public void shouldSortByStateAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.state().asc(),
        Comparator.comparing(c -> c.state().name()));
  }

  @TestTemplate
  public void shouldSortByStateDesc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.state().desc(),
        Comparator.<CaseEntity, String>comparing(c -> c.state().name()).reversed());
  }

  @TestTemplate
  public void shouldSortByTenantIdAsc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.tenantId().asc(),
        Comparator.comparing(CaseEntity::tenantId));
  }

  @TestTemplate
  public void shouldSortByTenantIdDesc(final CamundaRdbmsTestApplication testApplication) {
    testSorting(
        testApplication.getRdbmsService(),
        b -> b.tenantId().desc(),
        Comparator.comparing(CaseEntity::tenantId).reversed());
  }

  /**
   * Cases share one random process definition id prefix scope via the filter on the key range;
   * string columns use fixed-width, lower-case values so DB collation and Java ordering agree.
   */
  private void testSorting(
      final RdbmsService rdbmsService,
      final Function<CaseSort.Builder, ObjectBuilder<CaseSort>> sortBuilder,
      final Comparator<CaseEntity> comparator) {
    final var rdbmsWriters = rdbmsService.createWriter(PARTITION_ID);
    final var reader = rdbmsService.getCaseReader();
    final var scope = nextStringId().replace("-", "").substring(0, 12);

    final var random = new Random();
    for (int i = 0; i < 20; i++) {
      createAndSaveCase(
          rdbmsWriters,
          b ->
              b.businessId("b-%s-%05d".formatted(scope, random.nextInt(100_000)))
                  .title("t-%s-%05d".formatted(scope, random.nextInt(100_000)))
                  .processDefinitionId("p-%s-%05d".formatted(scope, random.nextInt(100_000)))
                  .tenantId("x-%s-%05d".formatted(scope, random.nextInt(100_000))));
    }

    final var items =
        reader
            .search(
                CaseQuery.of(
                    q ->
                        q.filter(f -> f.titleOperations(Operation.like("t-" + scope + "-*")))
                            .sort(sortBuilder)
                            .page(p -> p.from(0).size(100))),
                ResourceAccessChecks.disabled())
            .items();

    assertThat(items).hasSize(20);
    assertThat(items).isSortedAccordingTo(comparator);
  }
}
