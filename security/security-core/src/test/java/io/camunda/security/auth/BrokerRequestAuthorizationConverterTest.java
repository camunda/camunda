/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.security.auth;

import static io.camunda.security.entity.AuthenticationMethod.OIDC;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_ANONYMOUS_USER;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_CLIENT_ID;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_USERNAME;
import static io.camunda.zeebe.auth.Authorization.IS_CAMUNDA_GROUPS_ENABLED;
import static io.camunda.zeebe.auth.Authorization.IS_CAMUNDA_USERS_ENABLED;
import static io.camunda.zeebe.auth.Authorization.USER_GROUPS_CLAIMS;
import static io.camunda.zeebe.auth.Authorization.USER_TOKEN_CLAIMS;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import io.camunda.security.configuration.ProvidersConfiguration;
import io.camunda.security.configuration.SecurityConfiguration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

public class BrokerRequestAuthorizationConverterTest {

  @Test
  void shouldContainAnonymousClaim() {
    // given
    final var authentication = CamundaAuthentication.anonymous();
    final var converter = new BrokerRequestAuthorizationConverter(new SecurityConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(3);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_ANONYMOUS_USER, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, false);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, false);
  }

  @Test
  void shouldContainUsername() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("foo"));
    final var converter = new BrokerRequestAuthorizationConverter(new SecurityConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(3);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_USERNAME, "foo");
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, true);
  }

  @Test
  void shouldContainClientID() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.clientId("foo"));
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setMethod(OIDC);
    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(3);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_CLIENT_ID, "foo");
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, false);
  }

  @Test
  void shouldContainTokenClaims() {
    // given
    final Map<String, Object> claims = Map.of("sub", "foo");
    final var authentication = CamundaAuthentication.of(b -> b.claims(claims));
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setMethod(OIDC);
    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(3);
    assertThat(brokerRequestAuth).containsEntry(USER_TOKEN_CLAIMS, claims);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, false);
  }

  @Test
  void shouldContainGroupsIfClaimConfigured() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));

    final var oidcConfiguration = new OidcAuthenticationConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setOidc(oidcConfiguration);
    securityConfiguration.getAuthentication().setMethod(OIDC);

    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(3);
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, groups);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, false);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, false);
  }

  @Test
  void shouldIgnoreGroupsIfAuthenticationMethodNotOIDC() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));

    final var oidcConfiguration = new OidcAuthenticationConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setOidc(oidcConfiguration);

    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(2);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, true);
  }

  @Test
  void shouldNotInvokeGroupsSupplierWhenCamundaGroupsEnabled() {
    // given — default config: BASIC auth, no OIDC groupsClaim, so camundaGroupsEnabled=true and
    // the engine looks up groups itself.
    final var invoked = new AtomicBoolean();
    final var authentication =
        CamundaAuthentication.of(
            b ->
                b.user("foo")
                    .groupIdsSupplier(
                        () -> {
                          invoked.set(true);
                          return List.of("group1");
                        }));
    final var converter = new BrokerRequestAuthorizationConverter(new SecurityConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(invoked).isFalse();
    assertThat(brokerRequestAuth).doesNotContainKey(USER_GROUPS_CLAIMS);
    assertThat(brokerRequestAuth).containsEntry(AUTHORIZED_USERNAME, "foo");
  }

  @Test
  void shouldStoreLazyGroupsWhenCamundaGroupsDisabled() {
    // given — OIDC with groupsClaim (camundaGroupsEnabled=false); the engine consumes the groups,
    // so they must end up in the authorization map. Resolution itself stays deferred until the
    // downstream consumer reads the list.
    final var invoked = new AtomicBoolean();
    final var oidcConfiguration = new OidcAuthenticationConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setOidc(oidcConfiguration);
    securityConfiguration.getAuthentication().setMethod(OIDC);

    final var authentication =
        CamundaAuthentication.of(
            b ->
                b.user("foo")
                    .groupIdsSupplier(
                        () -> {
                          invoked.set(true);
                          return List.of("group1", "group2");
                        }));
    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then — entry is present; touching the value resolves the supplier exactly once
    assertThat(invoked).isFalse();
    assertThat(brokerRequestAuth).containsKey(USER_GROUPS_CLAIMS);
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, List.of("group1", "group2"));
    assertThat(invoked).isTrue();
  }

  @Test
  void shouldIgnoreGroupsIfClaimNotConfigured() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication = CamundaAuthentication.of(b -> b.groupIds(groups));

    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setMethod(OIDC);
    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).hasSize(2);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, true);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_USERS_ENABLED, false);
  }

  @Test
  void shouldContainGroupsOfAProviderWithAGroupsClaimInAMixedSetup() {
    // given
    final var groups = List.of("group1", "group2");
    final var authentication =
        CamundaAuthentication.of(
            b -> b.groupIds(groups).claims(Map.of("iss", "https://partner.example.com")));
    final var converter = new BrokerRequestAuthorizationConverter(mixedProvidersConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, groups);
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, false);
  }

  @Test
  void shouldNotReadGroupsOfAProviderWithoutAGroupsClaimInAMixedSetup() {
    // given
    final var authentication =
        CamundaAuthentication.of(
            b ->
                b.groupIds(List.of("group1")).claims(Map.of("iss", "https://default.example.com")));
    final var converter = new BrokerRequestAuthorizationConverter(mixedProvidersConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then: Camunda manages the groups of this provider's users, so the engine reads them itself
    assertThat(brokerRequestAuth).doesNotContainKey(USER_GROUPS_CLAIMS);
    // but a group of the other provider's claim can't be required to exist in Camunda
    assertThat(brokerRequestAuth).containsEntry(IS_CAMUNDA_GROUPS_ENABLED, false);
  }

  @Test
  void shouldContainEmptyGroupsIfClaimConfiguredAndTheTokenHasNoGroups() {
    // given
    final var oidcConfiguration = new OidcAuthenticationConfiguration();
    oidcConfiguration.setGroupsClaim("groups");
    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setOidc(oidcConfiguration);
    securityConfiguration.getAuthentication().setMethod(OIDC);
    final var converter = new BrokerRequestAuthorizationConverter(securityConfiguration);

    // when
    final var brokerRequestAuth =
        converter.convert(CamundaAuthentication.of(b -> b.groupIds(List.of())));

    // then: absent, the engine would give the user the stored memberships of its principal ID
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, List.of());
  }

  @Test
  void shouldContainEmptyGroupsOfATokenOfAProviderWithAGroupsClaimInAMixedSetup() {
    // given
    final var authentication =
        CamundaAuthentication.of(
            b -> b.groupIds(List.of()).claims(Map.of("iss", "https://partner.example.com")));
    final var converter = new BrokerRequestAuthorizationConverter(mixedProvidersConfiguration());

    // when
    final var brokerRequestAuth = converter.convert(authentication);

    // then
    assertThat(brokerRequestAuth).containsEntry(USER_GROUPS_CLAIMS, List.of());
  }

  private static SecurityConfiguration mixedProvidersConfiguration() {
    final var defaultOidc = new OidcAuthenticationConfiguration();
    defaultOidc.setIssuerUri("https://default.example.com");
    defaultOidc.setClientId("default-client");
    final var partnerOidc = new OidcAuthenticationConfiguration();
    partnerOidc.setIssuerUri("https://partner.example.com");
    partnerOidc.setGroupsClaim("groups");
    final var providers = new ProvidersConfiguration();
    providers.setOidc(Map.of("partner", partnerOidc));

    final var securityConfiguration = new SecurityConfiguration();
    securityConfiguration.getAuthentication().setMethod(OIDC);
    securityConfiguration.getAuthentication().setOidc(defaultOidc);
    securityConfiguration.getAuthentication().setProviders(providers);
    return securityConfiguration;
  }
}
