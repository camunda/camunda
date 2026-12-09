/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.handler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.camunda.authentication.config.controllers.TestApiController.DUMMY_V2_API_ENDPOINT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.util.Date;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Keys, tokens, IdP stubs and API calls for the bearer-chain tests against a WireMock IdP. */
final class JwksChainTestSupport {

  static final String CLIENT_ID = "camunda-client";
  static final String REALM = "camunda-test";
  static final String ENDPOINT_JWKS = "/realms/" + REALM + "/.well-known/jwks.json";
  static final String ENDPOINT_OIDC = "/realms/" + REALM + "/.well-known/openid-configuration";

  private JwksChainTestSupport() {}

  static String issuer(final int port) {
    return "http://localhost:" + port + "/realms/" + REALM;
  }

  static RSAKey newKey(final String kid) {
    try {
      return new RSAKeyGenerator(2048)
          .keyID(kid)
          .keyUse(KeyUse.SIGNATURE)
          .algorithm(JWSAlgorithm.RS256)
          .generate();
    } catch (final JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A token with the given kid in its header, signed with the given key. */
  static String token(final RSAKey signer, final String kid, final String issuer) {
    final var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(),
            new JWTClaimsSet.Builder()
                .subject("demo")
                .issuer(issuer)
                .claim("client_id", CLIENT_ID)
                .issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                .build());
    try {
      jwt.sign(new RSASSASigner(signer));
    } catch (final JOSEException e) {
      throw new IllegalStateException(e);
    }
    return jwt.serialize();
  }

  /** A token signed with the key and naming its kid, issued by the WireMock IdP on the port. */
  static String validToken(final RSAKey key, final int port) {
    return token(key, key.getKeyID(), issuer(port));
  }

  /** Stubs the discovery document, which the application context reads at startup. */
  static void stubDiscovery(final WireMockExtension wireMock) {
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_OIDC))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(wellKnown(wireMock.getPort()))));
  }

  static MvcTestResult callApi(final MockMvcTester mockMvcTester, final String token) {
    return mockMvcTester
        .get()
        .uri(DUMMY_V2_API_ENDPOINT)
        .accept(MediaType.APPLICATION_JSON)
        .header("Authorization", "Bearer " + token)
        .exchange();
  }

  static String jwks(final RSAKey key) {
    return new JWKSet(key.toPublicJWK()).toString();
  }

  static String wellKnown(final int port) {
    final var issuer = issuer(port);
    return """
        {
          "issuer": "%1$s",
          "authorization_endpoint": "%1$s/oauth/authorize",
          "token_endpoint": "%1$s/oauth/token",
          "userinfo_endpoint": "%1$s/userinfo",
          "jwks_uri": "%1$s/.well-known/jwks.json",
          "response_types_supported": ["code"],
          "subject_types_supported": ["public"],
          "id_token_signing_alg_values_supported": ["RS256"],
          "scopes_supported": ["openid"]
        }
        """
        .formatted(issuer);
  }
}
