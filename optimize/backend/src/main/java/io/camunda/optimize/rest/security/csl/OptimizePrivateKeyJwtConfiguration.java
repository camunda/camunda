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
 * Lets Optimize authenticate to the IdP with {@code private_key_jwt} (RFC 7523)
 * (camunda/camunda#73987).
 *
 * <p>CSL signs the token revocation itself, but not the login code exchange or the token refresh.
 * The host must supply these two clients. Without them, Spring Security rejects a {@code
 * private_key_jwt} client at the token endpoint. The Orchestration Cluster supplies the same two
 * beans. Optimize cannot reuse them, because they are in {@code camunda-authentication}.
 *
 * <p>The converter adds an assertion only for a {@code private_key_jwt} client. Thus clients with a
 * client secret do not change.
 *
 * <p>The component scan finds this class directly. Thus the class must carry the CSL flag condition
 * itself. In legacy mode, the CSL beans that it needs do not exist.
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

  /** Keeps the grants of the CSL default manager, so that only the refresh request changes. */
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
   * Sets RS256 explicitly, so that the algorithm does not depend on the key. The Orchestration
   * Cluster does the same.
   */
  private static <T extends AbstractOAuth2AuthorizationGrantRequest>
      NimbusJwtClientAuthenticationParametersConverter<T> clientAssertionConverter(
          final Function<ClientRegistration, JWK> jwkResolver) {
    final var converter = new NimbusJwtClientAuthenticationParametersConverter<T>(jwkResolver);
    converter.setJwtClientAssertionCustomizer(
        context -> context.getHeaders().algorithm(SignatureAlgorithm.RS256));
    return converter;
  }

  /** Caches the key, so that a token request does not read the keystore again. */
  private Function<ClientRegistration, JWK> jwkResolver(
      final AssertionJwkProvider assertionJwkProvider) {
    return registration ->
        resolvedJwks.computeIfAbsent(
            registration.getRegistrationId(), assertionJwkProvider::createJwk);
  }
}
