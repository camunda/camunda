/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.read.service;

import io.camunda.db.rdbms.read.RdbmsReaderConfig;
import io.camunda.db.rdbms.read.domain.CaseDbQuery;
import io.camunda.db.rdbms.read.mapper.CaseEntityMapper;
import io.camunda.db.rdbms.sql.CaseMapper;
import io.camunda.db.rdbms.sql.columns.CaseSearchColumn;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.search.clients.reader.CaseReader;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.core.authz.ResourceAccessChecks;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CaseDbReader extends AbstractEntityReader<CaseEntity> implements CaseReader {

  private static final Logger LOG = LoggerFactory.getLogger(CaseDbReader.class);
  private static final int CASE_KEYS_CHUNK_SIZE = 1000;

  private final CaseMapper caseMapper;

  public CaseDbReader(final CaseMapper caseMapper, final RdbmsReaderConfig readerConfig) {
    super(CaseSearchColumn.values(), readerConfig);
    this.caseMapper = caseMapper;
  }

  @Override
  public @Nullable CaseEntity getByKey(
      final long key, final ResourceAccessChecks resourceAccessChecks) {
    LOG.trace("[RDBMS DB] Search for case with key {}", key);
    final var dbModel = caseMapper.findOne(key);
    if (dbModel == null) {
      return null;
    }
    return CaseEntityMapper.toEntity(dbModel, caseMapper.findStages(List.of(key)));
  }

  @Override
  public SearchQueryResult<CaseEntity> search(
      final CaseQuery query, final ResourceAccessChecks resourceAccessChecks) {
    final var dbSort = convertSort(query.sort(), CaseSearchColumn.CASE_KEY);

    if (shouldReturnEmptyResult(resourceAccessChecks)) {
      return buildSearchQueryResult(0, List.of(), dbSort);
    }

    final var authorizedResourceIds =
        resourceAccessChecks
            .getAuthorizedResourceIdsByType()
            .getOrDefault(AuthorizationResourceType.PROCESS_DEFINITION.name(), List.of());
    final var dbPage = convertPaging(dbSort, query.page());
    final var dbQuery =
        CaseDbQuery.of(
            b ->
                b.filter(query.filter())
                    .authorizedResourceIds(authorizedResourceIds)
                    .authorizedTenantIds(resourceAccessChecks.getAuthorizedTenantIds())
                    .sort(dbSort)
                    .page(dbPage));

    LOG.trace("[RDBMS DB] Search for case with filter {}", dbQuery);
    return executePagedQuery(
        () -> caseMapper.count(dbQuery),
        () -> withStages(caseMapper.search(dbQuery)),
        dbPage,
        dbSort);
  }

  private List<CaseEntity> withStages(final List<CaseDbModel> cases) {
    if (cases.isEmpty()) {
      return List.of();
    }
    final var caseKeys = cases.stream().map(CaseDbModel::caseKey).toList();
    final Map<Long, List<CaseStageDbModel>> stagesByCase = new HashMap<>();
    for (int from = 0; from < caseKeys.size(); from += CASE_KEYS_CHUNK_SIZE) {
      final var to = Math.min(from + CASE_KEYS_CHUNK_SIZE, caseKeys.size());
      for (final var stage : caseMapper.findStages(new ArrayList<>(caseKeys.subList(from, to)))) {
        stagesByCase.computeIfAbsent(stage.caseKey(), k -> new ArrayList<>()).add(stage);
      }
    }
    return cases.stream()
        .map(c -> CaseEntityMapper.toEntity(c, stagesByCase.getOrDefault(c.caseKey(), List.of())))
        .toList();
  }
}
