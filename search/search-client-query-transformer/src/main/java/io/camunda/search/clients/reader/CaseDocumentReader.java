/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.reader;

import io.camunda.search.clients.SearchClientBasedQueryExecutor;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.CaseStageQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class CaseDocumentReader extends DocumentBasedReader implements CaseReader {

  public CaseDocumentReader(
      final SearchClientBasedQueryExecutor executor, final IndexDescriptor indexDescriptor) {
    super(executor, indexDescriptor);
  }

  @Override
  public CaseEntity getByKey(final long key, final ResourceAccessChecks resourceAccessChecks) {
    final CaseEntity caseEntity =
        getSearchExecutor()
            .getByQuery(
                CaseQuery.of(b -> b.filter(f -> f.caseKeys(key)).singleResult()),
                io.camunda.webapps.schema.entities.cases.CaseEntity.class);
    if (caseEntity == null) {
      return null;
    }
    return caseEntity.withStages(getStages(Operation.eq(key)));
  }

  @Override
  public SearchQueryResult<CaseEntity> search(
      final CaseQuery query, final ResourceAccessChecks resourceAccessChecks) {
    final SearchQueryResult<CaseEntity> cases =
        getSearchExecutor()
            .search(
                query,
                io.camunda.webapps.schema.entities.cases.CaseEntity.class,
                resourceAccessChecks);
    if (cases.items().isEmpty()) {
      return cases;
    }

    final List<Long> caseKeys = cases.items().stream().map(CaseEntity::caseKey).toList();
    final Map<Long, List<CaseStageEntity>> stagesByCase =
        getStages(Operation.in(caseKeys)).stream()
            .collect(Collectors.groupingBy(CaseStageEntity::caseKey));
    return cases.withItems(
        cases.items().stream()
            .map(c -> c.withStages(stagesByCase.getOrDefault(c.caseKey(), List.of())))
            .toList());
  }

  // The stages are read without checks: the cases they belong to already passed them.
  private List<CaseStageEntity> getStages(final Operation<Long> caseKeyOperation) {
    final SearchQueryResult<CaseStageEntity> stages =
        getSearchExecutor()
            .search(
                CaseStageQuery.of(
                    b ->
                        b.filter(f -> f.caseKeyOperations(caseKeyOperation))
                            .sort(sort -> sort.elementId().asc())
                            .unlimited()),
                io.camunda.webapps.schema.entities.cases.CaseStageEntity.class,
                ResourceAccessChecks.disabled());
    return stages.items();
  }
}
