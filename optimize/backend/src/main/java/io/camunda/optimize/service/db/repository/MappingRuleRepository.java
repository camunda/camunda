/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Mapping rules in the {@code mapping-rule} index. Writes refresh the index, so a change is visible
 * to the next access check.
 */
public interface MappingRuleRepository {

  Optional<MappingRuleDto> get(String mappingRuleId);

  /** The mapping rule with exactly this claim name and value, if any. */
  Optional<MappingRuleDto> getByClaim(String claimName, String claimValue);

  /** Returns every mapping rule, as CSL matches the token claims against all of them. */
  List<MappingRuleDto> getAll();

  /** One page of the mapping rules, ordered by mapping rule id. */
  SearchQueryResult<MappingRuleDto> search(SearchQueryPage page);

  /** One page of the mapping rules with the given ids, ordered by mapping rule id. */
  SearchQueryResult<MappingRuleDto> search(SearchQueryPage page, Collection<String> mappingRuleIds);

  /** Inserts the mapping rule, or replaces it when one with the same id exists. */
  void upsert(MappingRuleDto mappingRule);

  /**
   * Inserts the mapping rule unless one with the same id exists, atomically in the database, so
   * concurrent callers never overwrite each other. Returns whether it was inserted.
   */
  boolean insertIfAbsent(MappingRuleDto mappingRule);

  /**
   * Replaces the claim and name of an existing mapping rule.
   *
   * @return false when the mapping rule does not exist, in which case nothing is written
   */
  boolean update(MappingRuleDto mappingRule);

  /** Deletes the mapping rule; a no-op when it does not exist. */
  void delete(String mappingRuleId);
}
