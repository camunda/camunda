/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.identity.initialize;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceMatcher;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.AuthorizationScope;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.validation.AuthorizationValidator;
import io.camunda.security.validation.IdentifierValidator;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.util.Either;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class AuthorizationConfigurerTest {

  private static final ConfiguredAuthorization INVALID_WILDCARD_AUTH_MISSING_OWNER_TYPE =
      ConfiguredAuthorization.wildcard(
          null, "foo", AuthorizationResourceType.RESOURCE, Set.of(PermissionType.READ));
  private static final ConfiguredAuthorization VALID_WILDCARD_AUTH =
      ConfiguredAuthorization.wildcard(
          AuthorizationOwnerType.USER,
          "foo",
          AuthorizationResourceType.RESOURCE,
          Set.of(PermissionType.READ));
  private static final ConfiguredAuthorization VALID_ID_BASED_AUTH =
      ConfiguredAuthorization.idBased(
          AuthorizationOwnerType.USER,
          "bar",
          AuthorizationResourceType.RESOURCE,
          "123",
          Set.of(PermissionType.READ));
  private static final ConfiguredAuthorization VALID_PROPERTY_BASED_AUTH =
      ConfiguredAuthorization.propertyBased(
          AuthorizationOwnerType.USER,
          "baz",
          AuthorizationResourceType.USER,
          "propertyName",
          Set.of(PermissionType.READ));
  private static final AuthorizationValidator VALIDATOR =
      new AuthorizationValidator(
          new IdentifierValidator(Pattern.compile(".*"), Pattern.compile(".*")));

  @Test
  void shouldReturnViolationOnValidationFailure() {
    // when:
    final Either<List<String>, AuthorizationRecord> result =
        new AuthorizationConfigurer(VALIDATOR).configure(INVALID_WILDCARD_AUTH_MISSING_OWNER_TYPE);

    // then:
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft()).containsExactly("No ownerType provided");
  }

  @Test
  void shouldRejectAResourceTypeTheClusterDoesNotKnow() {
    // given - the shared catalogue also holds resource types of other products
    final var unknown =
        cslValueWithoutProtocolCounterpart(
            AuthorizationResourceType.values(),
            io.camunda.zeebe.protocol.record.value.AuthorizationResourceType.values());
    final var auth =
        ConfiguredAuthorization.wildcard(
            AuthorizationOwnerType.USER, "foo", unknown, Set.of(PermissionType.READ));

    // when
    final var result = new AuthorizationConfigurer(VALIDATOR).configure(auth);

    // then
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .contains(
            "resourceType '%s' is not supported by the Orchestration Cluster".formatted(unknown));
  }

  @Test
  void shouldRejectAPermissionTypeTheClusterDoesNotKnow() {
    // given - the shared catalogue also holds permission types of other products
    final var unknown =
        cslValueWithoutProtocolCounterpart(
            PermissionType.values(),
            io.camunda.zeebe.protocol.record.value.PermissionType.values());
    final var auth =
        ConfiguredAuthorization.wildcard(
            AuthorizationOwnerType.USER,
            "foo",
            AuthorizationResourceType.PROCESS_DEFINITION,
            Set.of(unknown));

    // when
    final var result = new AuthorizationConfigurer(VALIDATOR).configure(auth);

    // then
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .contains(
            "permissionType '%s' is not supported by the Orchestration Cluster".formatted(unknown));
  }

  private static <E extends Enum<E>> E cslValueWithoutProtocolCounterpart(
      final E[] cslValues, final Enum<?>[] protocolValues) {
    final var protocolNames = Arrays.stream(protocolValues).map(Enum::name).toList();
    return Arrays.stream(cslValues)
        .filter(value -> !protocolNames.contains(value.name()))
        .findFirst()
        .orElseThrow();
  }

  @ParameterizedTest(name = "[{index}]: {0}")
  @MethodSource("validAuthorizations")
  void shouldSuccessfullyConfigure(
      final ConfiguredAuthorization authorization, final AuthorizationRecord expected) {
    // when:
    final var result = new AuthorizationConfigurer(VALIDATOR).configure(authorization);

    // then:
    assertThat(result.isRight()).isTrue();
    assertThat(result.get()).isEqualTo(expected);
  }

  private static Stream<Arguments> validAuthorizations() {
    return Stream.of(
        arguments(
            named("Valid wildcard authorization", VALID_WILDCARD_AUTH),
            new AuthorizationRecord()
                .setOwnerType(AuthzModelMapper.toProtocol(VALID_WILDCARD_AUTH.ownerType()))
                .setOwnerId(VALID_WILDCARD_AUTH.ownerId())
                .setResourceType(AuthzModelMapper.toProtocol(VALID_WILDCARD_AUTH.resourceType()))
                .setResourceMatcher(
                    AuthzModelMapper.toProtocol(AuthorizationScope.WILDCARD.getMatcher()))
                .setResourceId(VALID_WILDCARD_AUTH.resourceId())
                .setPermissionTypes(
                    AuthzModelMapper.toProtocolPermissionTypes(VALID_WILDCARD_AUTH.permissions()))),
        arguments(
            named("Valid ID-based authorization", VALID_ID_BASED_AUTH),
            new AuthorizationRecord()
                .setOwnerType(AuthzModelMapper.toProtocol(VALID_ID_BASED_AUTH.ownerType()))
                .setOwnerId(VALID_ID_BASED_AUTH.ownerId())
                .setResourceType(AuthzModelMapper.toProtocol(VALID_ID_BASED_AUTH.resourceType()))
                .setResourceMatcher(AuthzModelMapper.toProtocol(AuthorizationResourceMatcher.ID))
                .setResourceId(VALID_ID_BASED_AUTH.resourceId())
                .setPermissionTypes(
                    AuthzModelMapper.toProtocolPermissionTypes(VALID_ID_BASED_AUTH.permissions()))),
        arguments(
            named("Valid PROPERTY-based authorization", VALID_PROPERTY_BASED_AUTH),
            new AuthorizationRecord()
                .setOwnerType(AuthzModelMapper.toProtocol(VALID_PROPERTY_BASED_AUTH.ownerType()))
                .setOwnerId(VALID_PROPERTY_BASED_AUTH.ownerId())
                .setResourceType(
                    AuthzModelMapper.toProtocol(VALID_PROPERTY_BASED_AUTH.resourceType()))
                .setResourceMatcher(
                    AuthzModelMapper.toProtocol(AuthorizationResourceMatcher.PROPERTY))
                .setResourcePropertyName(VALID_PROPERTY_BASED_AUTH.resourcePropertyName())
                .setPermissionTypes(
                    AuthzModelMapper.toProtocolPermissionTypes(
                        VALID_PROPERTY_BASED_AUTH.permissions()))));
  }

  @Test
  void shouldAggregateToViolations() {
    // given:
    final List<ConfiguredAuthorization> auths =
        List.of(
            VALID_WILDCARD_AUTH,
            INVALID_WILDCARD_AUTH_MISSING_OWNER_TYPE,
            INVALID_WILDCARD_AUTH_MISSING_OWNER_TYPE);

    // when:
    final var result = new AuthorizationConfigurer(VALIDATOR).configureEntities(auths);

    // then:
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft()).contains("No ownerType provided");
    assertThat(result.getLeft()).hasSize(2);
  }

  @Test
  void shouldAggregateToAuthorizationRecords() {
    // given:
    final List<ConfiguredAuthorization> auths =
        List.of(VALID_WILDCARD_AUTH, VALID_ID_BASED_AUTH, VALID_PROPERTY_BASED_AUTH);

    // when:
    final Either<List<String>, List<AuthorizationRecord>> result =
        new AuthorizationConfigurer(VALIDATOR).configureEntities(auths);

    // then:
    assertThat(result.isRight()).isTrue();
    assertThat(result.get()).hasSize(3);
  }
}
