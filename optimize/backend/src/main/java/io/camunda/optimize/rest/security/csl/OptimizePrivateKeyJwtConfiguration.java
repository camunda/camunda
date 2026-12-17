/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import com.nimbusds.jose.jwk.JWK;
import io.camunda.security.spring.oidc.AssertionJwkProvider;
import io.camunda.security.spring.oidc.OidcTokenEndpointCustomizer;
import io.camunda.security.spring.security.ProtectedOidcWebappCondition;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.endpoint.AbstractOAuth2AuthorizationGrantRequest;
import org.springframework.security.oauth2.client.endpoint.NimbusJwtClientAuthenticationParametersConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;

/**
 * Adds {@code private_key_jwt} client authentication (RFC 7523) to the Optimize login, the same way
 * the Orchestration Cluster does (camunda/camunda#73987).
 *
 * <p>CSL builds the assertion signing key ({@link AssertionJwkProvider}) and signs the token
 * revocation itself, but leaves two token requests to the host:
 *
 * <ul>
 *   <li>the login code exchange, through an {@link OidcTokenEndpointCustomizer} bean
 *   <li>the token refresh, through the {@link OAuth2AuthorizedClientManager} bean, which overrides
 *       CSL's {@code @ConditionalOnMissingBean} default
 * </ul>
 *
 * <p>Without them, a client that uses {@code private_key_jwt} fails at the token endpoint with
 * Spring Security's "This class supports client_secret_basic, client_secret_post, and none" error.
 * Both clients add an assertion only for a client registration that uses {@code private_key_jwt},
 * so a client with a client secret authenticates as before.
 *
 * <p>Active under the same condition as the CSL beans it extends: OIDC with the webapp enabled. It
 * also carries the CSL flag condition itself, because Optimize's component scan finds this class
 * directly, not only through {@link OptimizeCamundaSecurityConfig}. In legacy mode, the CSL beans
 * it needs do not exist, even when the CSL OIDC properties are set.
 */
@Configuration
@ConditionalOnProperty(
    name = "optimize.security.csl.enabled",
    havingValue = "true",
    matchIfMissing = true)
@Conditional(ProtectedOidcWebappCondition.class)
public class OptimizePrivateKeyJwtConfiguration {

  private final Map<String, JWK> resolvedJwks = new ConcurrentHashMap<>();

  @Bean
  public OidcTokenEndpointCustomizer oidcTokenEndpointCustomizer(
      final AssertionJwkProvider assertionJwkProvider) {
    return oidcTokenEndpointCustomizer(jwkResolver(assertionJwkProvider));
  }

  @Bean
  public OAuth2AuthorizedClientManager authorizedClientManager(
      final ClientRegistrationRepository clientRegistrationRepository,
      final OAuth2AuthorizedClientRepository authorizedClientRepository,
      final AssertionJwkProvider assertionJwkProvider) {
    return authorizedClientManager(
        clientRegistrationRepository,
        authorizedClientRepository,
        jwkResolver(assertionJwkProvider));
  }

  OidcTokenEndpointCustomizer oidcTokenEndpointCustomizer(
      final Function<ClientRegistration, JWK> jwkResolver) {
    return config -> {
      final var tokenResponseClient = new RestClientAuthorizationCodeTokenResponseClient();
      tokenResponseClient.addParametersConverter(
          OptimizePrivateKeyJwtConfiguration
              .<OAuth2AuthorizationCodeGrantRequest>clientAssertionConverter(jwkResolver));
      config.accessTokenResponseClient(tokenResponseClient);
    };
  }

  /** Same grants as CSL's default manager; only the refresh client adds the assertion. */
  OAuth2AuthorizedClientManager authorizedClientManager(
      final ClientRegistrationRepository clientRegistrationRepository,
      final OAuth2AuthorizedClientRepository authorizedClientRepository,
      final Function<ClientRegistration, JWK> jwkResolver) {
    final var refreshTokenResponseClient = new RestClientRefreshTokenTokenResponseClient();
    refreshTokenResponseClient.addParametersConverter(
        OptimizePrivateKeyJwtConfiguration.<OAuth2RefreshTokenGrantRequest>clientAssertionConverter(
            jwkResolver));

    final var manager =
        new DefaultOAuth2AuthorizedClientManager(
            clientRegistrationRepository, authorizedClientRepository);
    manager.setAuthorizedClientProvider(
        OAuth2AuthorizedClientProviderBuilder.builder()
            .authorizationCode()
            .refreshToken(refresh -> refresh.accessTokenResponseClient(refreshTokenResponseClient))
            .clientCredentials()
            .build());
    return manager;
  }

  /**
   * Signs the assertion with RS256, as the Orchestration Cluster does. The converter returns no
   * parameters for a registration that does not use {@code private_key_jwt}.
   */
  private static <T extends AbstractOAuth2AuthorizationGrantRequest>
      NimbusJwtClientAuthenticationParametersConverter<T> clientAssertionConverter(
          final Function<ClientRegistration, JWK> jwkResolver) {
    final var converter = new NimbusJwtClientAuthenticationParametersConverter<T>(jwkResolver);
    converter.setJwtClientAssertionCustomizer(
        context -> context.getHeaders().algorithm(SignatureAlgorithm.RS256));
    return converter;
  }

  /** Loads each registration's keystore once, not on every token request. */
  private Function<ClientRegistration, JWK> jwkResolver(
      final AssertionJwkProvider assertionJwkProvider) {
    return registration ->
        resolvedJwks.computeIfAbsent(
            registration.getRegistrationId(), assertionJwkProvider::createJwk);
  }
}
