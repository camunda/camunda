/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.protocol.model.PolicyAuthorization;
import io.camunda.fanout.protocol.model.PolicyAuthorizationKey;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyGroup;
import io.camunda.fanout.protocol.model.PolicyMappingRule;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.MappingRuleRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.group.GroupRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyAuthorizationDeleteEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyDeleteEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyMembershipEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationRecordValue;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.protocol.record.value.GroupRecordValue;
import io.camunda.zeebe.protocol.record.value.MappingRuleRecordValue;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.PolicyAuthorizationDeleteEntryValue;
import io.camunda.zeebe.protocol.record.value.PolicyDeleteEntryValue;
import io.camunda.zeebe.protocol.record.value.PolicyMembershipEntryValue;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateEntityType;
import io.camunda.zeebe.protocol.record.value.RoleRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantRecordValue;
import io.camunda.zeebe.util.Either;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Maps a Hub policy change set to a policy update record.
 *
 * <p>The record carries the whole change set; {@link PolicyChangeSetSplitter} cuts it into chunks.
 * Its entity deletions are in the apply order of {@code PolicyUpdateCommandMapper}: mapping rules,
 * groups, roles and then tenants, since a later section may still refer to an entity an earlier one
 * deletes.
 *
 * <p>The change set names entity, owner, resource, matcher and permission types as text, which the
 * library does not check against the broker's types. The mapper rejects a change set with a text
 * that names no such type, or a membership target other than a tenant, role or group, so no chunk
 * of it is ever written.
 */
@NullMarked
final class PolicyChangeSetMapper {

  /** The entity types that have members; a mapping rule has none. */
  private static final Set<PolicyUpdateEntityType> MEMBERSHIP_TARGETS =
      EnumSet.of(
          PolicyUpdateEntityType.TENANT, PolicyUpdateEntityType.ROLE, PolicyUpdateEntityType.GROUP);

  private PolicyChangeSetMapper() {}

  /**
   * Maps the change set to one policy update record that holds the whole change set; it has no
   * chunk index or count.
   *
   * @param seqNo the Hub sequence of the change set
   * @param updateId the ID of the policy update that applies the change set
   * @return the mapped change set, or why the change set cannot be applied
   */
  static Either<String, PolicyUpdateRecord> map(
      final PolicyChangeSetV1 changeSet, final long seqNo, final String updateId) {
    if (changeSet.kind() != PolicyChangeSetKind.DELTA) {
      return Either.left(
          "Expected policy change set of policy '%s' to be a DELTA, but it is a %s, which is not supported yet"
              .formatted(changeSet.policyId(), changeSet.kind()));
    }

    try {
      return Either.right(record(changeSet, seqNo, updateId));
    } catch (final UnknownTypeException e) {
      return Either.left(
          "Expected policy change set of policy '%s' to name only supported types, but %s"
              .formatted(changeSet.policyId(), e.getMessage()));
    }
  }

  private static PolicyUpdateRecord record(
      final PolicyChangeSetV1 changeSet, final long seqNo, final String updateId) {
    final var upserts = changeSet.upserts();
    final var deletions = changeSet.deletions();
    return new PolicyUpdateRecord()
        .setPolicyId(changeSet.policyId())
        .setPolicyVersion(changeSet.policyVersion())
        .setBasePolicyVersion(changeSet.basePolicyVersion())
        .setSeqNo(seqNo)
        .setUpdateId(updateId)
        .setTenants(mapAll(upserts.tenants(), PolicyChangeSetMapper::tenant))
        .setRoles(mapAll(upserts.roles(), PolicyChangeSetMapper::role))
        .setGroups(mapAll(upserts.groups(), PolicyChangeSetMapper::group))
        .setMappingRules(mapAll(upserts.mappingRules(), PolicyChangeSetMapper::mappingRule))
        .setMemberships(mapAll(upserts.memberships(), PolicyChangeSetMapper::membership))
        .setAuthorizations(mapAll(upserts.authorizations(), PolicyChangeSetMapper::authorization))
        .setAuthorizationDeletes(
            mapAll(deletions.authorizations(), PolicyChangeSetMapper::authorizationDelete))
        .setMembershipDeletes(mapAll(deletions.memberships(), PolicyChangeSetMapper::membership))
        .setDeletes(
            entityDeletes(
                deletions.mappingRuleIds(),
                deletions.groupIds(),
                deletions.roleIds(),
                deletions.tenantIds()));
  }

  private static <T, R> List<R> mapAll(final List<T> entries, final Function<T, R> mapper) {
    return entries.stream().map(mapper).toList();
  }

  private static TenantRecordValue tenant(final PolicyTenant tenant) {
    return new TenantRecord()
        .setTenantId(tenant.tenantId())
        .setName(tenant.name())
        .setDescription(orEmpty(tenant.description()));
  }

  private static RoleRecordValue role(final PolicyRole role) {
    return new RoleRecord()
        .setRoleId(role.roleId())
        .setName(role.name())
        .setDescription(orEmpty(role.description()));
  }

  private static GroupRecordValue group(final PolicyGroup group) {
    return new GroupRecord()
        .setGroupId(group.groupId())
        .setName(group.name())
        .setDescription(orEmpty(group.description()));
  }

  private static MappingRuleRecordValue mappingRule(final PolicyMappingRule rule) {
    return new MappingRuleRecord()
        .setMappingRuleId(rule.mappingRuleId())
        .setName(rule.name())
        .setClaimName(rule.claimName())
        .setClaimValue(rule.claimValue());
  }

  private static PolicyMembershipEntryValue membership(final PolicyMembership membership) {
    return new PolicyMembershipEntry()
        .setTargetType(parse("membership target type", membership.targetType(), MEMBERSHIP_TARGETS))
        .setTargetId(membership.targetId())
        .setMemberType(parse(EntityType.class, "membership member type", membership.memberType()))
        .setMemberId(membership.memberId());
  }

  private static AuthorizationRecordValue authorization(final PolicyAuthorization authorization) {
    final var key = authorization.key();
    final var record =
        new AuthorizationRecord()
            .setOwnerType(parse(AuthorizationOwnerType.class, "owner type", key.ownerType()))
            .setOwnerId(key.ownerId())
            .setResourceType(
                parse(AuthorizationResourceType.class, "resource type", key.resourceType()))
            .setResourceMatcher(
                parse(AuthorizationResourceMatcher.class, "resource matcher", key.matcher()))
            .setPermissionTypes(permissions(authorization.permissions()));
    if (key.resourceId() != null) {
      record.setResourceId(key.resourceId());
    }
    if (key.resourcePropertyName() != null) {
      record.setResourcePropertyName(key.resourcePropertyName());
    }
    return record;
  }

  private static PolicyAuthorizationDeleteEntryValue authorizationDelete(
      final PolicyAuthorizationKey key) {
    final var entry =
        new PolicyAuthorizationDeleteEntry()
            .setOwnerType(parse(AuthorizationOwnerType.class, "owner type", key.ownerType()))
            .setOwnerId(key.ownerId())
            .setResourceType(
                parse(AuthorizationResourceType.class, "resource type", key.resourceType()))
            .setResourceMatcher(
                parse(AuthorizationResourceMatcher.class, "resource matcher", key.matcher()));
    if (key.resourceId() != null) {
      entry.setResourceId(key.resourceId());
    }
    if (key.resourcePropertyName() != null) {
      entry.setResourcePropertyName(key.resourcePropertyName());
    }
    return entry;
  }

  private static Set<PermissionType> permissions(final List<String> permissions) {
    final var types = EnumSet.noneOf(PermissionType.class);
    permissions.forEach(
        permission -> types.add(parse(PermissionType.class, "permission type", permission)));
    return types;
  }

  /** The deletes of mapping rules, groups, roles and tenants, in this order. */
  private static List<PolicyDeleteEntryValue> entityDeletes(
      final List<String> mappingRuleIds,
      final List<String> groupIds,
      final List<String> roleIds,
      final List<String> tenantIds) {
    final var deletes = new ArrayList<PolicyDeleteEntryValue>();
    mappingRuleIds.forEach(id -> deletes.add(delete(PolicyUpdateEntityType.MAPPING_RULE, id)));
    groupIds.forEach(id -> deletes.add(delete(PolicyUpdateEntityType.GROUP, id)));
    roleIds.forEach(id -> deletes.add(delete(PolicyUpdateEntityType.ROLE, id)));
    tenantIds.forEach(id -> deletes.add(delete(PolicyUpdateEntityType.TENANT, id)));
    return deletes;
  }

  private static PolicyDeleteEntryValue delete(final PolicyUpdateEntityType type, final String id) {
    return new PolicyDeleteEntry().setEntityType(type).setId(id);
  }

  private static String orEmpty(final @Nullable String text) {
    return Objects.requireNonNullElse(text, "");
  }

  /** The constant of the given type with the given name; never the type's {@code UNSPECIFIED}. */
  private static <E extends Enum<E>> E parse(
      final Class<E> type, final String field, final String name) {
    return parse(
        field,
        name,
        Arrays.stream(type.getEnumConstants())
            .filter(constant -> !"UNSPECIFIED".equals(constant.name()))
            .toList());
  }

  /** The one of the allowed constants with the given name. */
  private static <E extends Enum<E>> E parse(
      final String field, final String name, final Collection<E> allowed) {
    for (final var constant : allowed) {
      if (constant.name().equals(name)) {
        return constant;
      }
    }
    throw new UnknownTypeException(
        "the %s '%s' is none of %s"
            .formatted(
                field, name, allowed.stream().map(Enum::name).collect(Collectors.joining(", "))));
  }

  private static final class UnknownTypeException extends RuntimeException {
    private UnknownTypeException(final String message) {
      super(message, null, false, false);
    }
  }
}
