/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.findAll;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.camunda.optimize.rest.security.CustomPreAuthenticatedAuthenticationProvider;
import io.camunda.optimize.rest.security.ccsm.CCSMSecurityConfigurerAdapter;
import io.camunda.optimize.service.security.AuthCookieService;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.SessionService;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpSession;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.context.AbstractSecurityWebApplicationInitializer;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Makes sure that the Optimize login works with {@code private_key_jwt} through the real CCSM
 * security chain.
 *
 * <p>A unit test cannot show that CSL uses the Optimize beans. Thus this test sends the login and
 * the token refresh through {@code springSecurityFilterChain}. Without the beans, both requests
 * fail with the Spring Security error "This class supports client_secret_basic, client_secret_post,
 * and none".
 *
 * <p>The IdP has two parts. {@link JwksTestServer} signs the ID token. WireMock serves the token
 * endpoint, so that the test can examine each token request.
 */
@WireMockTest
@Execution(ExecutionMode.SAME_THREAD)
class OptimizePrivateKeyJwtIntegrationTest {

  private static final String CLIENT_ID = "optimize";
  private static final String TOKEN_PATH = "/token";
  private static final String JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
  private static final String KEYSTORE = "csl/private-key-jwt-keystore.p12";
  private static final String KEY_ALIAS = "camunda-standalone";
  private static final String KEYSTORE_PASSWORD = "password";
  // The CSL default kid for this keystore. The IdP finds the key by this value.
  private static final String EXPECTED_KEY_ID = "opaYc1PqzH6XYGbL3KF4BK1rkNRS4IuMAfh3qPZILHo";

  private static JwksTestServer idp;

  private final MapSessionRepository sessionRepository =
      new MapSessionRepository(new ConcurrentHashMap<>());
  private String tokenUri;

  @BeforeAll
  static void startIdp() throws Exception {
    idp = JwksTestServer.start("idp-key");
  }

  @AfterAll
  static void stopIdp() {
    if (idp != null) {
      idp.stop();
    }
  }

  @BeforeEach
  void setUp(final WireMockRuntimeInfo wireMock) {
    tokenUri = wireMock.getHttpBaseUrl() + TOKEN_PATH;
  }

  @Test
  void shouldSendClientAssertionInLoginCodeExchange() {
    runner()
        .run(
            ctx -> {
              final Browser browser = new Browser(securityFilter(ctx));

              // when
              final MockHttpServletResponse callback = browser.login(3600);

              // then the login succeeds and the token request has an assertion
              assertThat(callback.getStatus())
                  .as("login callback, redirect: %s", callback.getRedirectedUrl())
                  .isEqualTo(302);
              assertThat(callback.getRedirectedUrl()).doesNotContain("error");
              final LoggedRequest tokenRequest = singleTokenRequest("authorization_code");
              assertPrivateKeyJwt(tokenRequest);
            });
  }

  @Test
  void shouldSendClientAssertionInTokenRefresh() {
    runner()
        .run(
            ctx -> {
              final Browser browser = new Browser(securityFilter(ctx));
              browser.login(1);

              // when the token expires after 1 s, the next request refreshes it. CSL applies no
              // clock skew to a token this short.
              final AtomicReference<MockHttpServletResponse> response = new AtomicReference<>();
              Awaitility.await("token refresh")
                  .atMost(Duration.ofSeconds(10))
                  .pollInterval(Duration.ofMillis(200))
                  .untilAsserted(
                      () -> {
                        response.set(browser.get("/"));
                        assertThat(tokenRequests("refresh_token")).isNotEmpty();
                      });

              // then the session stays valid and the refresh request has an assertion
              assertThat(response.get().getStatus())
                  .as("request after expiry, redirect: %s", response.get().getRedirectedUrl())
                  .isEqualTo(200);
              final LoggedRequest refreshRequest = singleTokenRequest("refresh_token");
              assertThat(form(refreshRequest)).containsEntry("refresh_token", "refresh-token-1");
              assertPrivateKeyJwt(refreshRequest);
            });
  }

  private WebApplicationContextRunner runner() {
    return new WebApplicationContextRunner()
        .withBean(ObjectMapper.class, ObjectMapper::new)
        .withBean(
            SessionRepositoryFilter.class, () -> new SessionRepositoryFilter<>(sessionRepository))
        .withBean(
            ConfigurationService.class, ConfigurationServiceBuilder::createDefaultConfiguration)
        .withBean(
            CustomPreAuthenticatedAuthenticationProvider.class,
            () -> mock(CustomPreAuthenticatedAuthenticationProvider.class))
        .withBean(SessionService.class, () -> mock(SessionService.class))
        .withBean(AuthCookieService.class, () -> mock(AuthCookieService.class))
        .withBean(CCSMTokenService.class, () -> mock(CCSMTokenService.class))
        .withUserConfiguration(
            CCSMSecurityConfigurerAdapter.class, OptimizeCamundaSecurityConfig.class)
        .withPropertyValues(
            "spring.profiles.active=ccsm",
            "optimize.security.csl.enabled=true",
            "camunda.security.authentication.catch-all-unhandled-paths-enabled=false",
            "camunda.security.authentication.method=oidc",
            "camunda.security.authentication.oidc.client-id=" + CLIENT_ID,
            "camunda.security.authentication.oidc.client-authentication-method=private_key_jwt",
            "camunda.security.authentication.oidc.assertion.keystore.path=" + keystorePath(),
            "camunda.security.authentication.oidc.assertion.keystore.password=" + KEYSTORE_PASSWORD,
            "camunda.security.authentication.oidc.assertion.keystore.key-alias=" + KEY_ALIAS,
            "camunda.security.authentication.oidc.assertion.keystore.key-password="
                + KEYSTORE_PASSWORD,
            "camunda.security.authentication.oidc.issuer-uri=" + idp.issuerUri(),
            "camunda.security.authentication.oidc.authorization-uri=" + idp.issuerUri() + "/auth",
            "camunda.security.authentication.oidc.jwk-set-uri=" + idp.issuerUri() + "/jwks",
            "camunda.security.authentication.oidc.token-uri=" + tokenUri);
  }

  private void stubTokenEndpoint(final String nonce, final long expiresInSeconds) throws Exception {
    stubFor(
        post(urlEqualTo(TOKEN_PATH))
            .withRequestBody(containing("grant_type="))
            .willReturn(tokenResponse(nonce, expiresInSeconds)));
    // A short-lived refreshed token could expire before the test reads the session, and then a
    // second refresh would follow. Thus only the login token is short-lived.
    stubFor(
        post(urlEqualTo(TOKEN_PATH))
            .atPriority(1)
            .withRequestBody(containing("grant_type=refresh_token"))
            .willReturn(tokenResponse(nonce, 3600)));
  }

  private static ResponseDefinitionBuilder tokenResponse(
      final String nonce, final long expiresInSeconds) throws Exception {
    final String body =
        new ObjectMapper()
            .writeValueAsString(
                Map.of(
                    "access_token", "access-token-1",
                    "token_type", "Bearer",
                    "expires_in", expiresInSeconds,
                    "refresh_token", "refresh-token-1",
                    "id_token", idToken(nonce)));
    return aResponse().withHeader("Content-Type", "application/json").withBody(body);
  }

  private static String idToken(final String nonce) throws Exception {
    final Date now = new Date();
    final JWTClaimsSet.Builder claims =
        new JWTClaimsSet.Builder()
            .issuer(idp.issuerUri())
            .subject("alice")
            .audience(CLIENT_ID)
            .issueTime(now)
            .expirationTime(new Date(now.getTime() + 300_000));
    if (nonce != null) {
      claims.claim("nonce", nonce);
    }
    final SignedJWT jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(idp.kid()).build(), claims.build());
    jwt.sign(idp.signer());
    return jwt.serialize();
  }

  private LoggedRequest singleTokenRequest(final String grantType) {
    final List<LoggedRequest> requests = tokenRequests(grantType);
    assertThat(requests).as("token requests with grant_type=%s", grantType).hasSize(1);
    return requests.get(0);
  }

  private List<LoggedRequest> tokenRequests(final String grantType) {
    return findAll(postRequestedFor(urlEqualTo(TOKEN_PATH))).stream()
        .filter(request -> grantType.equals(form(request).get("grant_type")))
        .toList();
  }

  private void assertPrivateKeyJwt(final LoggedRequest request) throws Exception {
    final Map<String, String> form = form(request);
    assertThat(request.getHeader("Authorization")).isNull();
    assertThat(form)
        .containsEntry("client_id", CLIENT_ID)
        .containsEntry("client_assertion_type", JWT_BEARER)
        .doesNotContainKey("client_secret");

    final SignedJWT assertion = SignedJWT.parse(form.get("client_assertion"));
    assertThat(assertion.verify(new RSASSAVerifier(keystorePublicKey()))).isTrue();
    assertThat(assertion.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
    assertThat(assertion.getHeader().getKeyID()).isEqualTo(EXPECTED_KEY_ID);
    assertThat(assertion.getJWTClaimsSet().getIssuer()).isEqualTo(CLIENT_ID);
    assertThat(assertion.getJWTClaimsSet().getSubject()).isEqualTo(CLIENT_ID);
    assertThat(assertion.getJWTClaimsSet().getAudience()).containsExactly(tokenUri);
  }

  private static Map<String, String> form(final LoggedRequest request) {
    return Arrays.stream(request.getBodyAsString().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            Collectors.toMap(
                pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                pair -> URLDecoder.decode(pair.length > 1 ? pair[1] : "", StandardCharsets.UTF_8),
                (first, second) -> first));
  }

  private static String keystorePath() {
    try {
      return Path.of(
              OptimizePrivateKeyJwtIntegrationTest.class
                  .getClassLoader()
                  .getResource(KEYSTORE)
                  .toURI())
          .toString();
    } catch (final Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static RSAPublicKey keystorePublicKey() throws Exception {
    try (InputStream in =
        OptimizePrivateKeyJwtIntegrationTest.class.getClassLoader().getResourceAsStream(KEYSTORE)) {
      final KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(in, KEYSTORE_PASSWORD.toCharArray());
      return (RSAPublicKey) keyStore.getCertificate(KEY_ALIAS).getPublicKey();
    }
  }

  private static Filter securityFilter(
      final org.springframework.context.ApplicationContext context) {
    return context.getBean(
        AbstractSecurityWebApplicationInitializer.DEFAULT_FILTER_NAME, Filter.class);
  }

  /** Keeps the session between requests, as a browser does. */
  private final class Browser {

    private final Filter securityFilter;
    private final List<Cookie> cookies = new ArrayList<>();
    private HttpSession session;

    private Browser(final Filter securityFilter) {
      this.securityFilter = securityFilter;
    }

    /** Returns the callback response, so that the test can check the login result. */
    MockHttpServletResponse login(final long accessTokenExpiresInSeconds) throws Exception {
      final MockHttpServletResponse authorize = get("/oauth2/authorization/oidc");
      assertThat(authorize.getStatus()).as("authorization request").isEqualTo(302);
      final Map<String, String> query =
          UriComponentsBuilder.fromUriString(authorize.getRedirectedUrl())
              .build()
              .getQueryParams()
              .toSingleValueMap();
      // Spring sends a hash of its nonce. The IdP must put this hash in the ID token.
      stubTokenEndpoint(
          URLDecoder.decode(query.get("nonce"), StandardCharsets.UTF_8),
          accessTokenExpiresInSeconds);

      final String redirectPath =
          URI.create(URLDecoder.decode(query.get("redirect_uri"), StandardCharsets.UTF_8))
              .getPath();
      return get(
          redirectPath
              + "?code=authorization-code&state="
              + URLDecoder.decode(query.get("state"), StandardCharsets.UTF_8));
    }

    MockHttpServletResponse get(final String uri) throws Exception {
      final URI parsed = URI.create(uri);
      final MockHttpServletRequest request = new MockHttpServletRequest("GET", parsed.getPath());
      if (parsed.getQuery() != null) {
        request.setQueryString(parsed.getQuery());
        UriComponentsBuilder.fromUriString(uri)
            .build()
            .getQueryParams()
            .forEach((name, values) -> request.addParameter(name, values.toArray(String[]::new)));
      }
      if (!cookies.isEmpty()) {
        request.setCookies(cookies.toArray(Cookie[]::new));
      }
      if (session != null) {
        request.setSession(session);
      }
      final MockHttpServletResponse response = new MockHttpServletResponse();

      securityFilter.doFilter(request, response, new MockFilterChain());

      for (final Cookie cookie : response.getCookies()) {
        cookies.removeIf(existing -> existing.getName().equals(cookie.getName()));
        cookies.add(cookie);
      }
      if (request.getSession(false) != null) {
        session = request.getSession(false);
      }
      return response;
    }
  }
}
