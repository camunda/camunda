/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.tomcat.OptimizeResourceConstants.REST_API_PATH;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.MemberSearchResult;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.security.csl.OptimizeAdminAccessFilter;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.GroupAdminService;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.OidcGroupsClaimCondition;
import io.camunda.security.api.model.authz.EntityType;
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
 * Manages the groups of Optimize's access store and their members.
 *
 * <p>Every call requires {@code optimize-admin}, enforced by {@link OptimizeAdminAccessFilter}. Not
 * documented until the store becomes the default.
 */
@RestController
@Conditional({CslAccessStoreCondition.class, OidcGroupsClaimCondition.Absent.class})
@RequestMapping(REST_API_PATH + GroupAdminRestService.GROUP_ADMIN_PATH)
public class GroupAdminRestService {

  public static final String GROUP_ADMIN_PATH = "/admin/groups";

  private final GroupAdminService service;
  private final MappingRuleAdminService mappingRuleService;

  public GroupAdminRestService(
      final GroupAdminService service, final MappingRuleAdminService mappingRuleService) {
    this.service = service;
    this.mappingRuleService = mappingRuleService;
  }

  @PostMapping("/search")
  public SearchQueryResult<GroupDto> getGroups(
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service.getGroups(query);
  }

  @GetMapping("/{groupId}")
  public GroupDto getGroup(@PathVariable final String groupId) {
    return service.getGroup(groupId);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public GroupDto createGroup(@RequestBody final GroupDto group) {
    return service.createGroup(group);
  }

  @PutMapping("/{groupId}")
  public GroupDto updateGroup(
      @PathVariable final String groupId, @RequestBody final GroupDto group) {
    return service.updateGroup(new GroupDto(groupId, group.name(), group.description()));
  }

  @DeleteMapping("/{groupId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteGroup(@PathVariable final String groupId) {
    service.deleteGroup(groupId);
  }

  @PostMapping("/{groupId}/{memberType:users|clients}/search")
  public SearchQueryResult<MemberSearchResult> getMembers(
      @PathVariable final String groupId,
      @PathVariable final String memberType,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service
        .getMembers(groupId, AdminMemberPaths.memberType(memberType), query)
        .map(member -> MemberSearchResult.of(member.memberType(), member.memberId()));
  }

  @PostMapping("/{groupId}/mapping-rules/search")
  public SearchQueryResult<MappingRuleDto> getMappingRules(
      @PathVariable final String groupId,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return mappingRuleService.getMappingRules(
        service.getMemberIds(groupId, EntityType.MAPPING_RULE), query);
  }

  @PutMapping("/{groupId}/{memberType:users|clients|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void addMember(
      @PathVariable final String groupId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.addMember(groupId, AdminMemberPaths.memberType(memberType), memberId);
  }

  @DeleteMapping("/{groupId}/{memberType:users|clients|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeMember(
      @PathVariable final String groupId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.removeMember(groupId, AdminMemberPaths.memberType(memberType), memberId);
  }
}
