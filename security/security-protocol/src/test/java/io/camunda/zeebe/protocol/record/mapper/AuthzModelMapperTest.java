/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.record.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceMatcher;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.AuthorizationScope;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class AuthzModelMapperTest {

  @Test
  void shouldRoundTripAuthorizationOwnerType() {
    assertThat(
            AuthzModelMapper.fromProtocol(AuthzModelMapper.toProtocol(AuthorizationOwnerType.USER)))
        .isEqualTo(AuthorizationOwnerType.USER);
  }

  @Test
  void shouldRoundTripAuthorizationResourceMatcher() {
    assertThat(
            AuthzModelMapper.fromProtocol(
                AuthzModelMapper.toProtocol(AuthorizationResourceMatcher.PROPERTY)))
        .isEqualTo(AuthorizationResourceMatcher.PROPERTY);
  }

  @Test
  void shouldRoundTripAuthorizationResourceType() {
    assertThat(
            AuthzModelMapper.fromProtocol(
                AuthzModelMapper.toProtocol(AuthorizationResourceType.RESOURCE)))
        .isEqualTo(AuthorizationResourceType.RESOURCE);
  }

  @Test
  void shouldRoundTripEntityType() {
    assertThat(AuthzModelMapper.fromProtocol(AuthzModelMapper.toProtocol(EntityType.MAPPING_RULE)))
        .isEqualTo(EntityType.MAPPING_RULE);
  }

  @Test
  void shouldRoundTripPermissionTypeSet() {
    final Set<PermissionType> permissions =
        new HashSet<>(Arrays.asList(PermissionType.READ, PermissionType.UPDATE));
    assertThat(
            AuthzModelMapper.fromProtocolPermissionTypes(
                AuthzModelMapper.toProtocolPermissionTypes(permissions)))
        .containsExactlyInAnyOrderElementsOf(permissions);
  }

  @Test
  void shouldRoundTripSuspendProcessInstancePermissionTypes() {
    final Set<PermissionType> permissions =
        new HashSet<>(
            Arrays.asList(
                PermissionType.SUSPEND_PROCESS_INSTANCE,
                PermissionType.CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE));
    assertThat(
            AuthzModelMapper.fromProtocolPermissionTypes(
                AuthzModelMapper.toProtocolPermissionTypes(permissions)))
        .containsExactlyInAnyOrderElementsOf(permissions);
  }

  @Test
  void shouldRoundTripAuthorizationScope() {
    final AuthorizationScope scope =
        new AuthorizationScope(AuthorizationResourceMatcher.PROPERTY, "", "tenantId");
    assertThat(AuthzModelMapper.fromProtocol(AuthzModelMapper.toProtocol(scope))).isEqualTo(scope);
  }

  @Test
  void shouldMapEveryKnownCslAuthorizationResourceTypeToProtocol() {
    for (final AuthorizationResourceType value : AuthorizationResourceType.values()) {
      AuthzModelMapper.toProtocolIfKnown(value)
          .ifPresent(
              protocol ->
                  assertThat(AuthzModelMapper.fromProtocol(protocol))
                      .as("round trip of %s", value)
                      .isEqualTo(value));
    }
  }

  @Test
  void shouldMapEveryKnownCslPermissionTypeToProtocol() {
    for (final PermissionType value : PermissionType.values()) {
      AuthzModelMapper.toProtocolIfKnown(value)
          .ifPresent(
              protocol ->
                  assertThat(AuthzModelMapper.fromProtocol(protocol))
                      .as("round trip of %s", value)
                      .isEqualTo(value));
    }
  }

  @Test
  void shouldNotMapCslTypesTheOrchestrationClusterDoesNotKnow() {
    // given - the shared catalogue also holds types of other products, which have no protocol
    // counterpart
    final List<String> protocolNames =
        Arrays.stream(io.camunda.zeebe.protocol.record.value.AuthorizationResourceType.values())
            .map(Enum::name)
            .collect(Collectors.toList());
    final List<AuthorizationResourceType> unknown =
        Arrays.stream(AuthorizationResourceType.values())
            .filter(value -> !protocolNames.contains(value.name()))
            .collect(Collectors.toList());

    // when - then
    assertThat(unknown)
        .allSatisfy(value -> assertThat(AuthzModelMapper.toProtocolIfKnown(value)).isEmpty());
  }

  @Test
  void shouldMapEveryProtocolAuthorizationResourceTypeToCsl() {
    for (final io.camunda.zeebe.protocol.record.value.AuthorizationResourceType value :
        io.camunda.zeebe.protocol.record.value.AuthorizationResourceType.values()) {
      assertThat(AuthzModelMapper.toProtocol(AuthzModelMapper.fromProtocol(value)))
          .as("round trip of %s", value)
          .isEqualTo(value);
    }
  }

  @Test
  void shouldMapEveryProtocolPermissionTypeToCsl() {
    for (final io.camunda.zeebe.protocol.record.value.PermissionType value :
        io.camunda.zeebe.protocol.record.value.PermissionType.values()) {
      assertThat(AuthzModelMapper.toProtocol(AuthzModelMapper.fromProtocol(value)))
          .as("round trip of %s", value)
          .isEqualTo(value);
    }
  }

  @Test
  void shouldSupportSamePermissionTypesAsCslForEveryProtocolResourceType() {
    for (final io.camunda.zeebe.protocol.record.value.AuthorizationResourceType value :
        io.camunda.zeebe.protocol.record.value.AuthorizationResourceType.values()) {
      assertThat(AuthzModelMapper.fromProtocolPermissionTypes(value.getSupportedPermissionTypes()))
          .as("supported permission types of %s", value)
          .containsExactlyInAnyOrderElementsOf(
              AuthzModelMapper.fromProtocol(value).getSupportedPermissionTypes());
    }
  }
}
