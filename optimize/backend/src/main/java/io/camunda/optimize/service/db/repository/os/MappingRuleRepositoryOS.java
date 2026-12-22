/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.os;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.MAPPING_RULE_INDEX_NAME;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.matchAll;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.CLAIM_NAME;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.CLAIM_VALUE;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.MAPPING_RULE_ID;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.reader.OpensearchReaderUtil;
import io.camunda.optimize.service.db.os.writer.OpenSearchWriterUtil;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.util.configuration.condition.OpenSearchCondition;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.opensearch.client.opensearch._types.OpType;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.DeleteRequest;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.UpdateRequest;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(OpenSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class MappingRuleRepositoryOS implements MappingRuleRepository {

  private final OptimizeOpenSearchClient osClient;

  public MappingRuleRepositoryOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public Optional<MappingRuleDto> get(final String mappingRuleId) {
    final GetResponse<Map> response =
        osClient.get(
            new GetRequest.Builder().index(MAPPING_RULE_INDEX_NAME).id(mappingRuleId),
            Map.class,
            "Could not read mapping rule " + mappingRuleId);
    return response.found()
        ? Optional.ofNullable(response.source()).map(MappingRuleDto::fromDocument)
        : Optional.empty();
  }

  @Override
  public Optional<MappingRuleDto> getByClaim(final String claimName, final String claimValue) {
    return osClient
        .search(
            new SearchRequest.Builder()
                .index(MAPPING_RULE_INDEX_NAME)
                .query(and(term(CLAIM_NAME, claimName), term(CLAIM_VALUE, claimValue)))
                .size(1),
            Map.class,
            "Could not read mapping rule for claim " + claimName + "=" + claimValue)
        .hits()
        .hits()
        .stream()
        .findFirst()
        .flatMap(hit -> Optional.ofNullable(hit.source()))
        .map(MappingRuleDto::fromDocument);
  }

  @Override
  public SearchQueryResult<MappingRuleDto> search(final SearchQueryPage page) {
    return searchPage(matchAll(), page);
  }

  @Override
  public SearchQueryResult<MappingRuleDto> search(
      final SearchQueryPage page, final Collection<String> mappingRuleIds) {
    if (mappingRuleIds.isEmpty()) {
      return new SearchQueryResult<>(List.of(), 0);
    }
    return searchPage(stringTerms(MAPPING_RULE_ID, mappingRuleIds), page);
  }

  private SearchQueryResult<MappingRuleDto> searchPage(
      final Query query, final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
        MAPPING_RULE_INDEX_NAME,
        query,
        List.of(MAPPING_RULE_ID),
        page,
        MappingRuleDto::fromDocument,
        "Could not read mapping rules");
  }

  @Override
  public List<MappingRuleDto> getAll() {
    return osClient
        .scrollValues(
            new SearchRequest.Builder()
                .index(MAPPING_RULE_INDEX_NAME)
                .query(matchAll())
                .size(LIST_FETCH_LIMIT),
            Map.class)
        .stream()
        .map(document -> MappingRuleDto.fromDocument((Map<String, Object>) document))
        .toList();
  }

  @Override
  public void upsert(final MappingRuleDto mappingRule) {
    index(mappingRule, OpType.Index);
  }

  @Override
  public boolean update(final MappingRuleDto mappingRule) {
    try {
      osClient.update(
          new UpdateRequest.Builder<Void, Map<String, Object>>()
              .index(MAPPING_RULE_INDEX_NAME)
              .id(mappingRule.mappingRuleId())
              .doc(mappingRule.toDocument())
              .refresh(Refresh.True),
          "Could not update mapping rule " + mappingRule.mappingRuleId());
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isNotFound(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean insertIfAbsent(final MappingRuleDto mappingRule) {
    try {
      index(mappingRule, OpType.Create);
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  private void index(final MappingRuleDto mappingRule, final OpType opType) {
    osClient.index(
        new IndexRequest.Builder<Map<String, Object>>()
            .index(MAPPING_RULE_INDEX_NAME)
            .id(mappingRule.mappingRuleId())
            .opType(opType)
            .refresh(Refresh.True)
            .document(mappingRule.toDocument()));
  }

  @Override
  public void delete(final String mappingRuleId) {
    osClient.delete(
        new DeleteRequest.Builder()
            .index(MAPPING_RULE_INDEX_NAME)
            .id(mappingRuleId)
            .refresh(Refresh.True),
        "Could not delete mapping rule " + mappingRuleId);
  }
}
