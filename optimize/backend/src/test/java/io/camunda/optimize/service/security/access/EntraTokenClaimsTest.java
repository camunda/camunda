/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryTenants;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.authz.AuthorizationChecker;
import io.camunda.security.core.authz.LazyTokenClaimsConverter;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Real Microsoft Entra ID token claims, anonymized, through the converter and the access store
 * Optimize uses, so the Entra behavior is checked without an Entra tenant. The claims are in {@code
 * src/test/resources/entra-claims}: a user signed in through the Optimize app, a user in too many
 * groups for the token to carry them, a client, and a client's v1 token.
 */
class EntraTokenClaimsTest {

  private static final String OPTIMIZE = "optimize";
  private static final String OPTIMIZE_APP = "00000000-0000-0000-0000-000000000001";
  private static final String OPTIMIZE_USERS_GROUP = "00000000-0000-0000-0000-000000000008";

  private final InMemoryAuthorizations authorizations = new InMemoryAuthorizations();

  @Test
  void shouldTakeAnEntraUserForTheAppTheUserSignedInThroughWithTheChartClaims() throws IOException {
    // given the claims of the Helm chart: a user token also carries azp
    final var claims = claims("user");

    // when
    final var authentication = authenticate("preferred_username", "azp", false, claims);

    // then
    assertThat(authentication.authenticatedUsername()).isNull();
    assertThat(authentication.authenticatedClientId()).isEqualTo(OPTIMIZE_APP);
  }

  @Test
  void shouldTakeAnEntraUserForTheUserWhenTheUsernameClaimIsPreferred() throws IOException {
    // given
    final var claims = claims("user");

    // when
    final var authentication = authenticate("preferred_username", "azp", true, claims);

    // then
    assertThat(authentication.authenticatedUsername()).isEqualTo("mi-poc-alice@example.com");
    assertThat(authentication.authenticatedClientId()).isNull();
  }

  @Test
  void shouldTakeAnEntraClientForTheClientWhenTheUsernameClaimIsPreferred() throws IOException {
    // given
    final var claims = claims("client-v2");

    // when
    final var authentication = authenticate("preferred_username", "azp", true, claims);

    // then
    assertThat(authentication.authenticatedUsername()).isNull();
    assertThat(authentication.authenticatedClientId()).isEqualTo(claims.get("azp"));
  }

  @Test
  void shouldResolveAGrantOnAnEntraGroupOnlyForAUserWhoseTokenCarriesTheGroups()
      throws IOException {
    // given both users are in the group, but the second is in too many groups for the token
    grantGroup(OPTIMIZE_USERS_GROUP);

    // when
    final var inTheToken = permissions(claims("user"));
    final var overage = permissions(claims("user-overage"));

    // then
    assertThat(inTheToken).containsExactly(PermissionType.ACCESS);
    assertThat(overage).isEmpty();
  }

  @Test
  void shouldRejectAnEntraVersionOneToken() throws IOException {
    // given
    final var claims = claims("client-v1");

    // when / then
    assertThatThrownBy(() -> authenticate("preferred_username", "appid", true, claims))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("v2.0 is required");
  }

  private Set<PermissionType> permissions(final Map<String, Object> claims) {
    return new AuthorizationChecker(new StoreAuthorizationScopeAdapter(authorizations))
        .collectPermissionTypes(
            OPTIMIZE,
            AuthorizationResourceType.COMPONENT,
            authenticate("preferred_username", "azp", true, claims));
  }

  private void grantGroup(final String groupId) {
    authorizations.upsert(
        CslAccessStoreInitializer.initializedAuthorization(
            AuthorizationOwnerType.GROUP,
            groupId,
            AuthorizationResourceType.COMPONENT,
            OPTIMIZE,
            Set.of(PermissionType.ACCESS)));
  }

  private static CamundaAuthentication authenticate(
      final String usernameClaim,
      final String clientIdClaim,
      final boolean preferUsernameClaim,
      final Map<String, Object> claims) {
    final var properties = new CamundaSecurityLibraryProperties();
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    final var membership =
        new StoreMembershipAdapter(
            new InMemoryMappingRules(),
            new InMemoryGroups(),
            new InMemoryRoles(),
            new InMemoryTenants(),
            properties);
    return new LazyTokenClaimsConverter(
            usernameClaim, clientIdClaim, preferUsernameClaim, membership)
        .convert(claims);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> claims(final String name) throws IOException {
    try (final InputStream in =
        EntraTokenClaimsTest.class.getResourceAsStream("/entra-claims/" + name + ".json")) {
      return new ObjectMapper().readValue(in, Map.class);
    }
  }
}
