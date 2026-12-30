/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.security.migration.Plan.Member;
import java.util.Collection;
import java.util.function.Predicate;

/**
 * Writes a {@link Plan} to the store with creates only: parents, then members, then grants, so a
 * member is never written before its parent. Every write is keyed by a deterministic id and skips
 * what already exists, so instances can apply the same plan at the same time, and a run that
 * crashed halfway is completed by the next one.
 */
public class MigrationApplier {

  private final RoleRepository roles;
  private final GroupRepository groups;
  private final TenantRepository tenants;
  private final MappingRuleRepository mappingRules;
  private final AuthorizationRepository authorizations;

  public MigrationApplier(
      final RoleRepository roles,
      final GroupRepository groups,
      final TenantRepository tenants,
      final MappingRuleRepository mappingRules,
      final AuthorizationRepository authorizations) {
    this.roles = roles;
    this.groups = groups;
    this.tenants = tenants;
    this.mappingRules = mappingRules;
    this.authorizations = authorizations;
  }

  /** Applies the plan and returns the number of documents it created. */
  public int apply(final Plan plan) {
    return createAll(plan.tenants().values(), tenants::createIfAbsent)
        + createAll(plan.roles().values(), roles::createIfAbsent)
        + createAll(plan.groups().values(), groups::createIfAbsent)
        + createAll(plan.mappingRules().values(), mappingRules::insertIfAbsent)
        + createAll(plan.members(), this::addMember)
        + createAll(plan.authorizations().values(), authorizations::insertIfAbsent);
  }

  private boolean addMember(final Member member) {
    return switch (member.parentKind()) {
      case ROLE ->
          roles.addMember(member.parentId(), new RoleMemberDto(member.type(), member.memberId()));
      case GROUP ->
          groups.addMember(member.parentId(), new GroupMemberDto(member.type(), member.memberId()));
      case TENANT ->
          tenants.addMember(
              member.parentId(), new TenantMemberDto(member.type(), member.memberId()));
    };
  }

  private static <T> int createAll(final Collection<T> items, final Predicate<T> createIfAbsent) {
    return (int) items.stream().filter(createIfAbsent).count();
  }
}
