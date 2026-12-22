/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.tomcat.OptimizeResourceConstants.REST_API_PATH;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.security.csl.OptimizeAdminAccessFilter;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Manages the mapping rules of Optimize's access store.
 *
 * <p>Every call requires {@code optimize-admin}, enforced by {@link OptimizeAdminAccessFilter}. Not
 * documented until the store becomes the default.
 */
@RestController
@Conditional(CslAccessStoreCondition.class)
@RequestMapping(REST_API_PATH + MappingRuleAdminRestService.MAPPING_RULE_ADMIN_PATH)
public class MappingRuleAdminRestService {

  public static final String MAPPING_RULE_ADMIN_PATH = "/admin/mapping-rules";

  private final MappingRuleAdminService service;

  public MappingRuleAdminRestService(final MappingRuleAdminService service) {
    this.service = service;
  }

  @PostMapping("/search")
  public SearchQueryResult<MappingRuleDto> getMappingRules(
      @Valid @RequestBody(required = false) final SearchQueryRequest<?> query) {
    return service.getMappingRules(query);
  }

  @GetMapping("/{mappingRuleId}")
  public MappingRuleDto getMappingRule(@PathVariable final String mappingRuleId) {
    return service.getMappingRule(mappingRuleId);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public MappingRuleDto createMappingRule(@RequestBody final MappingRuleDto mappingRule) {
    return service.createMappingRule(mappingRule);
  }

  @PutMapping("/{mappingRuleId}")
  public MappingRuleDto updateMappingRule(
      @PathVariable final String mappingRuleId, @RequestBody final MappingRuleDto mappingRule) {
    return service.updateMappingRule(
        new MappingRuleDto(
            mappingRuleId, mappingRule.claimName(), mappingRule.claimValue(), mappingRule.name()));
  }

  @DeleteMapping("/{mappingRuleId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteMappingRule(@PathVariable final String mappingRuleId) {
    service.deleteMappingRule(mappingRuleId);
  }
}
