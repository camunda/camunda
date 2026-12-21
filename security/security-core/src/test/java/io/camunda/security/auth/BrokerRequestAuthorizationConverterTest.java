/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.security.auth;

import static io.camunda.security.api.model.config.AuthenticationMethod.OIDC;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_ANONYMOUS_USER;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_CLIENT_ID;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_USERNAME;
import static io.camunda.zeebe.auth.Authorization.USER_GROUPS_CLAIMS;
import static io.camunda.zeebe.auth.Authorization.USER_TOKEN_CLAIMS;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.security.api.model.config.oidc.OidcConfiguration;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;

public class BrokerRequestAuthorizationConverterTest {

  private static final String KEYCLOAK_ISSUER = "https://keycloak.example.com";
  private static final String PARTNER_ISSUER = "https://partner.example.com";

  @Test
  void shouldOnlyContainAuthenticationClaimsWhenAuthorizationAndMultiTenancyDisabled() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("foo"));
    final var converter =
        new BrokerRequestAuthorizationConverter(
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then — identity claims are present (for audit logging), but no authorization claims
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_USERNAME, "foo");
    assertThat(brokerRequestAuth).doesNotContainKey(USER_TOKEN_CLAIMS);
    assertThat(brokerRequestAuth).doesNotContainKey(USER_GROUPS_CLAIMS);
  }

  @Test
  void shouldContainAnonymousClaim() {
    // given
    final var authentication = CamundaAuthentication.anonymous();
    final var converter =
        new BrokerRequestAuthorizationConverter(
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_ANONYMOUS_USER, true);
  }

  @Test
  void shouldContainUsername() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("foo"));
    final var converter =
        new BrokerRequestAuthorizationConverter(
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_USERNAME, "foo");
  }

  @Test
  void shouldContainClientID() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.clientId("foo"));
    final var converter =
        new BrokerRequestAuthorizationConverter(EngineSecurityConfigurations.defaultConfig());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_CLIENT_ID, "foo");
  }

  @Test
  void shouldContainTokenClaims() {
    // given
    final Map<String, Object> claims = Map.<String, Object>of("sub", "foo");
    final var authentication = CamundaAuthentication.of(b -> b.claims(claims));
    final var converter =
        new BrokerRequestAuthorizationConverter(EngineSecurityConfigurations.defaultConfig());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(USER_TOKEN_CLAIMS, claims);
  }

  @Test
  void shouldContainGroupsIfClaimConfigured() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));

    final var oidcConfiguration = new OidcConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var auth = new AuthenticationConfiguration();
    auth.setOidc(oidcConfiguration);
    auth.setMethod(OIDC);
    final var config = createEngineSecurityConfig(auth);
    final var converter = new BrokerRequestAuthorizationConverter(config);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(1);
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, groups);
  }

  @Test
  void shouldContainEmptyGroupsIfClaimConfiguredAndTheTokenHasNoGroups() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(List.of()));

    final var oidcConfiguration = new OidcConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var auth = new AuthenticationConfiguration();
    auth.setOidc(oidcConfiguration);
    auth.setMethod(OIDC);
    final var converter = new BrokerRequestAuthorizationConverter(createEngineSecurityConfig(auth));

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then the engine must not fall back to the stored memberships of the principal
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, List.of());
  }

  @Test
  void shouldIgnoreGroupsIfAuthenticationMethodNotOIDC() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));

    final var oidcConfiguration = new OidcConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var auth = new AuthenticationConfiguration();
    auth.setOidc(oidcConfiguration);
    final var config = createEngineSecurityConfig(auth);
    final var converter = new BrokerRequestAuthorizationConverter(config);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(0);
  }

  @Test
  void shouldIgnoreGroupsIfClaimNotConfigured() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));
    final var converter =
        new BrokerRequestAuthorizationConverter(EngineSecurityConfigurations.defaultConfig());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(0);
  }

  @Test
  void shouldNotInvokeGroupsSupplierWhenNoGroupsClaimConfigured() {
    // given — OIDC with authorizations enabled and no groupsClaim configured. Groups would
    // otherwise come from a DB lookup, which we don't want on the broker request path; the engine
    // resolves groups from its own membershipState in that case.
    final var invoked = new AtomicBoolean();
    final var oidcConfiguration = new OidcConfiguration();
    // no groupsClaim set
    final var auth = new AuthenticationConfiguration();
    auth.setMethod(OIDC);
    auth.setOidc(oidcConfiguration);
    final var config = createEngineSecurityConfig(auth);

    final var authentication =
        CamundaAuthentication.of(
            b ->
                b.user("foo")
                    .groupIdsSupplier(
                        () -> {
                          invoked.set(true);
                          return List.of("group1");
                        }));
    final var converter = new BrokerRequestAuthorizationConverter(config);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(invoked).isFalse();
    assertThat(brokerRequestAuth).doesNotContainKey(USER_GROUPS_CLAIMS);
  }

  @Test
  void shouldContainTheGroupsOfATokenOfAProviderWithAGroupsClaimInAMixedSetup() {
    // given
    final var groups = List.of("engineering");
    final var authentication =
        CamundaAuthentication.of(
            b -> b.user("foo").groupIds(groups).claims(Map.of("iss", KEYCLOAK_ISSUER)));
    final var converter =
        new BrokerRequestAuthorizationConverter(createEngineSecurityConfig(mixedProviders()));

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, groups);
  }

  @Test
  void shouldContainEmptyGroupsOfATokenOfAProviderWithAGroupsClaimInAMixedSetup() {
    // given
    final var authentication =
        CamundaAuthentication.of(
            b -> b.user("foo").groupIds(List.of()).claims(Map.of("iss", KEYCLOAK_ISSUER)));
    final var converter =
        new BrokerRequestAuthorizationConverter(createEngineSecurityConfig(mixedProviders()));

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then the stored memberships of a same-named user of the other provider must not apply
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, List.of());
  }

  @Test
  void shouldNotReadTheGroupsOfATokenOfAProviderWithoutAGroupsClaimInAMixedSetup() {
    // given - the engine resolves this user's groups from its own membership state
    final var invoked = new AtomicBoolean();
    final var authentication =
        CamundaAuthentication.of(
            b ->
                b.user("foo")
                    .claims(Map.of("iss", PARTNER_ISSUER))
                    .groupIdsSupplier(
                        () -> {
                          invoked.set(true);
                          return List.of("group1");
                        }));
    final var converter =
        new BrokerRequestAuthorizationConverter(createEngineSecurityConfig(mixedProviders()));

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(invoked).isFalse();
    assertThat(brokerRequestAuth).doesNotContainKey(USER_GROUPS_CLAIMS);
  }

  /** One named provider with a groups claim and one without. */
  private static AuthenticationConfiguration mixedProviders() {
    final var auth = new AuthenticationConfiguration();
    auth.setMethod(OIDC);
    final var keycloak = new OidcConfiguration();
    keycloak.setClientId("client");
    keycloak.setIssuerUri(KEYCLOAK_ISSUER);
    keycloak.setGroupsClaim("groups");
    final var partner = new OidcConfiguration();
    partner.setClientId("client");
    partner.setIssuerUri(PARTNER_ISSUER);
    auth.getProviders().getOidc().put("keycloak", keycloak);
    auth.getProviders().getOidc().put("partner", partner);
    return auth;
  }

  private static @NonNull EngineSecurityConfig createEngineSecurityConfig(
      final AuthenticationConfiguration auth) {
    return new EngineSecurityConfig(
        auth,
        /* authorizationsEnabled= */ true,
        /* multiTenancyChecksEnabled= */ false,
        new InitializationConfiguration(),
        EngineSecurityConfigurations.ID_VALIDATION_PATTERN,
        EngineSecurityConfigurations.GROUP_ID_VALIDATION_PATTERN);
  }
}
