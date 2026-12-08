/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetParseException;
import com.nimbusds.jose.jwk.source.JWKSetRetrievalException;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.camunda.authentication.exception.IdentityProviderUnavailableException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

@ExtendWith(OutputCaptureExtension.class)
final class OidcAccessTokenDecoderFactoryTest {

  private static final String ISSUER_A = "http://issuer-a.test";
  private static final String ISSUER_B = "http://issuer-b.test";

  static Stream<Arguments> jwksRetrievalFailures() {
    return Stream.of(
        Arguments.of(
            "connect timeout",
            new JWKSetRetrievalException(
                "Retrieval of JWK set failed: http://user:s3cret@idp.test/certs",
                new SocketTimeoutException("connect timed out"))),
        Arguments.of(
            "read timeout",
            new JWKSetRetrievalException("Read timed out", new SocketTimeoutException("read"))),
        Arguments.of(
            "refused connection",
            new JWKSetRetrievalException("refused", new ConnectException("Connection refused"))),
        Arguments.of(
            "I/O error", new JWKSetRetrievalException("I/O error", new IOException("broken pipe"))),
        Arguments.of(
            "cache refresh timeout",
            new JWKSetUnavailableException("Timeout while waiting for cache refresh")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("jwksRetrievalFailures")
  void shouldReportAJwksRetrievalFailureAsAnUnavailableIdentityProvider(
      final String name, final JWKSetUnavailableException failure) {
    // given a decoder that fails the way NimbusJwtDecoder does when the key source fails
    final var wrapped = new JwtException("An error occurred", failure);
    final JwtDecoder delegate = decoderFailingWith(wrapped);

    // when // then
    assertThatThrownBy(
            () -> OidcAccessTokenDecoderFactory.wrapJwksRetrievalFailures(delegate).decode("t"))
        .isInstanceOf(IdentityProviderUnavailableException.class)
        .hasCause(failure)
        .hasMessage("The JWK Set of the identity provider cannot be retrieved");
  }

  @Test
  void shouldKeepAnUnparsableJwkSetAsAServerError() {
    // given
    final var failure =
        new JwtException("An error occurred", new JWKSetParseException("bad", null));
    final JwtDecoder delegate = decoderFailingWith(failure);

    // when // then
    assertThatThrownBy(
            () -> OidcAccessTokenDecoderFactory.wrapJwksRetrievalFailures(delegate).decode("t"))
        .isSameAs(failure);
  }

  @Test
  void shouldKeepARejectedTokenAsABadJwt() {
    // given
    final var failure = new BadJwtException("Signed JWT rejected: no matching key(s) found");
    final JwtDecoder delegate = decoderFailingWith(failure);

    // when // then
    assertThatThrownBy(
            () -> OidcAccessTokenDecoderFactory.wrapJwksRetrievalFailures(delegate).decode("t"))
        .isSameAs(failure);
  }

  @Test
  void shouldKeepAnyOtherDecoderFailureUnchanged() {
    // given
    final var failure = new JwtException("An error occurred", new IllegalStateException("other"));
    final JwtDecoder delegate = decoderFailingWith(failure);

    // when // then
    assertThatThrownBy(
            () -> OidcAccessTokenDecoderFactory.wrapJwksRetrievalFailures(delegate).decode("t"))
        .isSameAs(failure);
  }

  @Test
  void shouldReportAnUnreachableJwkSetEndpointFromTheRealDecoderAsAnUnavailableIdentityProvider()
      throws JOSEException {
    // given a decoder whose JWKS endpoint refuses connections
    final var decoder =
        factory()
            .createAccessTokenDecoder(
                registration("single", ISSUER_A, "http://localhost:1/jwks.json"));

    // when // then
    assertThatThrownBy(() -> decoder.decode(token(ISSUER_A)))
        .isInstanceOf(IdentityProviderUnavailableException.class)
        .hasCauseInstanceOf(JWKSetUnavailableException.class);
  }

  @Test
  void shouldReportAnUnreachableJwkSetEndpointFromTheMultiProviderDecoderAsUnavailable()
      throws JOSEException {
    // given a decoder for two providers whose JWKS endpoints refuse connections
    final var decoder =
        factory()
            .createIssuerAwareAccessTokenDecoder(
                List.of(
                    registration("a", ISSUER_A, "http://localhost:1/a/jwks.json"),
                    registration("b", ISSUER_B, "http://localhost:1/b/jwks.json")));

    // when // then
    assertThatThrownBy(() -> decoder.decode(token(ISSUER_A)))
        .isInstanceOf(IdentityProviderUnavailableException.class)
        .hasCauseInstanceOf(JWKSetUnavailableException.class);
  }

  @Test
  void shouldNotLogTheAdditionalJwkSetUris(final CapturedOutput output) {
    // given
    final var registration = registration("a", ISSUER_A, "http://idp.test/certs");
    final var loggerName = OidcAccessTokenDecoderFactory.class.getName();
    Configurator.setLevel(loggerName, Level.DEBUG);

    // when
    try {
      factory()
          .createAccessTokenDecoder(
              registration, List.of("https://u:s3cret@idp.test/extra?token=s3cret"));
    } finally {
      Configurator.setLevel(loggerName, (Level) null);
    }

    // then
    assertThat(output).contains("Additional JWK Set URIs: 1").doesNotContain("s3cret");
  }

  private static OidcAccessTokenDecoderFactory factory() {
    final var tokenValidatorFactory = mock(TokenValidatorFactory.class);
    when(tokenValidatorFactory.createTokenValidator(any()))
        .thenReturn(jwt -> OAuth2TokenValidatorResult.success());
    return new OidcAccessTokenDecoderFactory(new JWSKeySelectorFactory(), tokenValidatorFactory);
  }

  private static String token(final String issuer) throws JOSEException {
    final var key =
        new RSAKeyGenerator(2048)
            .keyID("kid")
            .keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.RS256)
            .generate();
    final var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("kid").build(),
            new JWTClaimsSet.Builder()
                .subject("test")
                .issuer(issuer)
                .expirationTime(new Date(System.currentTimeMillis() + 60_000))
                .build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  private static JwtDecoder decoderFailingWith(final JwtException failure) {
    return token -> {
      throw failure;
    };
  }

  private static ClientRegistration registration(
      final String registrationId, final String issuer, final String jwkSetUri) {
    return ClientRegistration.withRegistrationId(registrationId)
        .clientId("client")
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri("http://localhost/callback")
        .authorizationUri("http://localhost/auth")
        .tokenUri("http://localhost/token")
        .issuerUri(issuer)
        .jwkSetUri(jwkSetUri)
        .build();
  }
}
