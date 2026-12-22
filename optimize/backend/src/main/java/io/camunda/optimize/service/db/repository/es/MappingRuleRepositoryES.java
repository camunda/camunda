/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.MAPPING_RULE_INDEX_NAME;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.CLAIM_NAME;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.CLAIM_VALUE;
import static io.camunda.optimize.service.db.schema.index.MappingRuleIndex.MAPPING_RULE_ID;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeDeleteRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeGetRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeIndexRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeUpdateRequestBuilderES;
import io.camunda.optimize.service.db.es.reader.ElasticsearchReaderUtil;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class MappingRuleRepositoryES implements MappingRuleRepository {

  private final OptimizeElasticsearchClient esClient;
  private final ConfigurationService configurationService;
  private final ObjectMapper objectMapper;

  public MappingRuleRepositoryES(
      final OptimizeElasticsearchClient esClient,
      final ConfigurationService configurationService,
      final ObjectMapper objectMapper) {
    this.esClient = esClient;
    this.configurationService = configurationService;
    this.objectMapper = objectMapper;
  }

  @Override
  public Optional<MappingRuleDto> get(final String mappingRuleId) {
    try {
      final GetResponse<Map> response =
          esClient.get(
              OptimizeGetRequestBuilderES.of(
                  g -> g.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME).id(mappingRuleId)),
              Map.class);
      return response.found()
          ? Optional.ofNullable(response.source()).map(MappingRuleDto::fromDocument)
          : Optional.empty();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read mapping rule " + mappingRuleId, e);
    }
  }

  @Override
  public Optional<MappingRuleDto> getByClaim(final String claimName, final String claimValue) {
    final SearchResponse<Map> response;
    try {
      response =
          esClient.search(
              OptimizeSearchRequestBuilderES.of(
                  s ->
                      s.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME)
                          .query(and(term(CLAIM_NAME, claimName), term(CLAIM_VALUE, claimValue)))
                          .size(1)),
              Map.class);
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not read mapping rule for claim " + claimName + "=" + claimValue, e);
    }
    return response.hits().hits().stream()
        .findFirst()
        .flatMap(hit -> Optional.ofNullable(hit.source()))
        .map(MappingRuleDto::fromDocument);
  }

  @Override
  public SearchQueryResult<MappingRuleDto> search(final SearchQueryPage page) {
    return searchPage(Query.of(q -> q.matchAll(m -> m)), page);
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
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        MAPPING_RULE_INDEX_NAME,
        query,
        List.of(MAPPING_RULE_ID),
        page,
        MappingRuleDto::fromDocument,
        "Could not read mapping rules");
  }

  @Override
  public List<MappingRuleDto> getAll() {
    final int scrollTimeout =
        configurationService.getElasticSearchConfiguration().getScrollTimeoutInSeconds();
    final SearchResponse<Map> response;
    try {
      response =
          esClient.search(
              OptimizeSearchRequestBuilderES.of(
                  s ->
                      s.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME)
                          .query(q -> q.matchAll(m -> m))
                          .size(LIST_FETCH_LIMIT)
                          .scroll(Time.of(t -> t.time(scrollTimeout + "s")))),
              Map.class);
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read mapping rules", e);
    }
    return ElasticsearchReaderUtil.retrieveAllScrollResults(
            response, Map.class, objectMapper, esClient, scrollTimeout)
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
      esClient.update(
          OptimizeUpdateRequestBuilderES.<Object, Map<String, Object>>of(
              u ->
                  u.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME)
                      .id(mappingRule.mappingRuleId())
                      .doc(mappingRule.toDocument())
                      .refresh(Refresh.True)),
          Object.class);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.NOT_FOUND.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not update mapping rule " + mappingRule.mappingRuleId(), e);
    }
  }

  @Override
  public boolean insertIfAbsent(final MappingRuleDto mappingRule) {
    try {
      index(mappingRule, OpType.Create);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    }
  }

  private void index(final MappingRuleDto mappingRule, final OpType opType) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME)
                      .id(mappingRule.mappingRuleId())
                      .opType(opType)
                      .refresh(Refresh.True)
                      .document(mappingRule.toDocument())));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not persist mapping rule " + mappingRule.mappingRuleId(), e);
    }
  }

  @Override
  public void delete(final String mappingRuleId) {
    try {
      esClient.delete(
          OptimizeDeleteRequestBuilderES.of(
              d ->
                  d.optimizeIndex(esClient, MAPPING_RULE_INDEX_NAME)
                      .id(mappingRuleId)
                      .refresh(Refresh.True)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not delete mapping rule " + mappingRuleId, e);
    }
  }
}
