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
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.CaseStageQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.List;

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
    return new CaseEntity(
        caseEntity.caseKey(),
        caseEntity.processInstanceKey(),
        caseEntity.processDefinitionId(),
        caseEntity.tenantId(),
        caseEntity.businessId(),
        caseEntity.title(),
        caseEntity.state(),
        getStages(key));
  }

  @Override
  public SearchQueryResult<CaseEntity> search(
      final CaseQuery query, final ResourceAccessChecks resourceAccessChecks) {
    return getSearchExecutor()
        .search(
            query, io.camunda.webapps.schema.entities.cases.CaseEntity.class, resourceAccessChecks);
  }

  // The access to the case is decided by the caller, who checks the fetched case.
  private List<CaseStageEntity> getStages(final long caseKey) {
    final SearchQueryResult<CaseStageEntity> stages =
        getSearchExecutor()
            .search(
                CaseStageQuery.of(
                    b ->
                        b.filter(f -> f.caseKeys(caseKey))
                            .sort(sort -> sort.elementId().asc())
                            .unlimited()),
                io.camunda.webapps.schema.entities.cases.CaseStageEntity.class,
                ResourceAccessChecks.disabled());
    return stages.items();
  }
}
