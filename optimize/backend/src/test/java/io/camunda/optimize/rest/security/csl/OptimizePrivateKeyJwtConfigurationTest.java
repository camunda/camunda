/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.client.OAuth2LoginConfigurer;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;

@WireMockTest
class OptimizePrivateKeyJwtConfigurationTest {

  private static final String TOKEN_PATH = "/token";
  private static final String CLIENT_ID = "optimize";
  private static final String JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

  private final OptimizePrivateKeyJwtConfiguration config =
      new OptimizePrivateKeyJwtConfiguration();
  private RSAKey signingKey;
  private Function<ClientRegistration, JWK> jwkResolver;
  private String baseUrl;

  @BeforeEach
  void setUp(final WireMockRuntimeInfo wireMock) throws Exception {
    baseUrl = wireMock.getHttpBaseUrl();
    signingKey = new RSAKeyGenerator(2048).keyID("test-kid").generate();
    jwkResolver = registration -> signingKey;
    stubFor(
        post(urlEqualTo(TOKEN_PATH))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"access_token":"new-access-token","token_type":"Bearer",
                         "expires_in":300,"refresh_token":"new-refresh-token"}""")));
  }

  @Test
  void shouldSendClientAssertionInLoginCodeExchangeForPrivateKeyJwtClient() throws Exception {
    // given
    final ClientRegistration registration =
        registration(ClientAuthenticationMethod.PRIVATE_KEY_JWT);

    // when
    loginTokenResponseClient().getTokenResponse(codeGrantRequest(registration));

    // then
    assertPrivateKeyJwtRequest(lastTokenRequest());
  }

  @Test
  void shouldSendClientAssertionInTokenRefreshForPrivateKeyJwtClient() throws Exception {
    // given
    final ClientRegistration registration =
        registration(ClientAuthenticationMethod.PRIVATE_KEY_JWT);
    final OAuth2AuthorizedClientManager manager =
        config.authorizedClientManager(
            new InMemoryClientRegistrationRepository(registration),
            mock(OAuth2AuthorizedClientRepository.class),
            jwkResolver);

    // when
    final OAuth2AuthorizedClient refreshed = manager.authorize(refreshRequest(registration));

    // then
    assertThat(refreshed.getAccessToken().getTokenValue()).isEqualTo("new-access-token");
    final LoggedRequest request = lastTokenRequest();
    assertThat(form(request)).containsEntry("grant_type", "refresh_token");
    assertPrivateKeyJwtRequest(request);
  }

  @Test
  void shouldKeepClientSecretAuthenticationForClientSecretClient() {
    // given
    final ClientRegistration registration =
        registration(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);

    // when
    loginTokenResponseClient().getTokenResponse(codeGrantRequest(registration));

    // then
    final LoggedRequest request = lastTokenRequest();
    assertThat(request.getHeader("Authorization")).startsWith("Basic ");
    assertThat(form(request)).doesNotContainKeys("client_assertion", "client_assertion_type");
  }

  @Test
  void shouldKeepClientSecretAuthenticationInTokenRefreshForClientSecretClient() {
    // SaaS uses this path: Auth0 with client_secret_basic refreshes through the new manager.
    // given
    final ClientRegistration registration =
        registration(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
    final OAuth2AuthorizedClientManager manager =
        config.authorizedClientManager(
            new InMemoryClientRegistrationRepository(registration),
            mock(OAuth2AuthorizedClientRepository.class),
            jwkResolver);

    // when
    final OAuth2AuthorizedClient refreshed = manager.authorize(refreshRequest(registration));

    // then
    assertThat(refreshed.getAccessToken().getTokenValue()).isEqualTo("new-access-token");
    final LoggedRequest request = lastTokenRequest();
    assertThat(request.getHeader("Authorization")).startsWith("Basic ");
    assertThat(form(request))
        .containsEntry("grant_type", "refresh_token")
        .doesNotContainKeys("client_assertion", "client_assertion_type");
  }

  @SuppressWarnings("unchecked")
  private OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest>
      loginTokenResponseClient() {
    final OAuth2LoginConfigurer<HttpSecurity>.TokenEndpointConfig tokenEndpoint =
        mock(OAuth2LoginConfigurer.TokenEndpointConfig.class);
    config.oidcTokenEndpointCustomizer(jwkResolver).customize(tokenEndpoint);
    final ArgumentCaptor<OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest>>
        client = ArgumentCaptor.forClass(OAuth2AccessTokenResponseClient.class);
    verify(tokenEndpoint).accessTokenResponseClient(client.capture());
    return client.getValue();
  }

  private void assertPrivateKeyJwtRequest(final LoggedRequest request) throws Exception {
    final Map<String, String> form = form(request);
    assertThat(request.getHeader("Authorization")).isNull();
    assertThat(form).containsEntry("client_assertion_type", JWT_BEARER);
    assertThat(form).doesNotContainKey("client_secret");

    final SignedJWT assertion = SignedJWT.parse(form.get("client_assertion"));
    assertThat(assertion.verify(new RSASSAVerifier(signingKey.toRSAPublicKey()))).isTrue();
    assertThat(assertion.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
    assertThat(assertion.getHeader().getKeyID()).isEqualTo("test-kid");
    assertThat(assertion.getJWTClaimsSet().getIssuer()).isEqualTo(CLIENT_ID);
    assertThat(assertion.getJWTClaimsSet().getSubject()).isEqualTo(CLIENT_ID);
    assertThat(assertion.getJWTClaimsSet().getAudience()).containsExactly(baseUrl + TOKEN_PATH);
  }

  private ClientRegistration registration(final ClientAuthenticationMethod method) {
    final ClientRegistration.Builder builder =
        ClientRegistration.withRegistrationId("oidc")
            .clientId(CLIENT_ID)
            .clientAuthenticationMethod(method)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("http://localhost/sso-callback")
            .authorizationUri(baseUrl + "/authorize")
            .tokenUri(baseUrl + TOKEN_PATH);
    if (ClientAuthenticationMethod.CLIENT_SECRET_BASIC.equals(method)) {
      builder.clientSecret("secret");
    }
    return builder.build();
  }

  private static OAuth2AuthorizationCodeGrantRequest codeGrantRequest(
      final ClientRegistration registration) {
    final OAuth2AuthorizationRequest authorizationRequest =
        OAuth2AuthorizationRequest.authorizationCode()
            .authorizationUri(registration.getProviderDetails().getAuthorizationUri())
            .clientId(CLIENT_ID)
            .redirectUri(registration.getRedirectUri())
            .state("state")
            .build();
    final OAuth2AuthorizationResponse authorizationResponse =
        OAuth2AuthorizationResponse.success("code")
            .redirectUri(registration.getRedirectUri())
            .state("state")
            .build();
    return new OAuth2AuthorizationCodeGrantRequest(
        registration, new OAuth2AuthorizationExchange(authorizationRequest, authorizationResponse));
  }

  private static OAuth2AuthorizeRequest refreshRequest(final ClientRegistration registration) {
    final OAuth2AccessToken expiredAccessToken =
        new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER,
            "old-access-token",
            Instant.now().minusSeconds(600),
            Instant.now().minusSeconds(300));
    final OAuth2AuthorizedClient authorizedClient =
        new OAuth2AuthorizedClient(
            registration,
            "user",
            expiredAccessToken,
            new OAuth2RefreshToken("old-refresh-token", Instant.now().minusSeconds(600)));
    return OAuth2AuthorizeRequest.withAuthorizedClient(authorizedClient)
        .principal(new TestingAuthenticationToken("user", null))
        .attribute(HttpServletRequest.class.getName(), new MockHttpServletRequest())
        .attribute(HttpServletResponse.class.getName(), new MockHttpServletResponse())
        .build();
  }

  private static LoggedRequest lastTokenRequest() {
    final List<LoggedRequest> requests = findAll(postRequestedFor(urlEqualTo(TOKEN_PATH)));
    assertThat(requests).hasSize(1);
    return requests.get(0);
  }

  private static Map<String, String> form(final LoggedRequest request) {
    return Arrays.stream(request.getBodyAsString().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            Collectors.toMap(
                pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                pair -> URLDecoder.decode(pair.length > 1 ? pair[1] : "", StandardCharsets.UTF_8)));
  }
}
