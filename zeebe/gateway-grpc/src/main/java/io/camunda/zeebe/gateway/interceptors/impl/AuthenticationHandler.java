/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.interceptors.impl;

import io.camunda.search.entities.UserEntity;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.security.auth.CamundaAuthentication;
import io.camunda.security.auth.OidcGroupsLoader;
import io.camunda.security.auth.OidcPrincipalLoader;
import io.camunda.security.auth.OidcPrincipalLoader.OidcPrincipals;
import io.camunda.security.auth.TokenIssuer;
import io.camunda.security.configuration.AuthenticationConfiguration;
import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import io.camunda.security.oidc.OidcClaimsProvider;
import io.camunda.service.UserServices;
import io.camunda.zeebe.util.Either;
import io.grpc.Context;
import io.grpc.Status;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

/** Used by the {@link AuthenticationInterceptor} to authenticate incoming requests. */
public sealed interface AuthenticationHandler {
  Context.Key<String> USERNAME = Context.key("io.camunda.zeebe:username");
  Context.Key<String> CLIENT_ID = Context.key("io.camunda.zeebe:client_id");
  Context.Key<List<String>> GROUPS_CLAIMS = Context.key("io.camunda.zeebe:groups_claims");
  Context.Key<Boolean> IS_CAMUNDA_USERS_ENABLED = Context.key("is_camunda_users_enabled");
  Context.Key<Boolean> IS_CAMUNDA_GROUPS_ENABLED = Context.key("is_camunda_groups_enabled");

  /**
   * Applies authentication logic for the given authorization header. Must not throw exceptions, but
   * return a {@link Status} if the authentication failed.
   *
   * @return either a {@link Status} if the authentication failed, or a {@link Context} with
   *     authentication information if the authentication succeeded.
   */
  Either<Status, Context> authenticate(String authorizationHeader);

  final class Oidc implements AuthenticationHandler {
    public static final Context.Key<Map<String, Object>> USER_CLAIMS =
        Context.key("io.camunda.zeebe:user_claim");

    public static final String BEARER_PREFIX = "Bearer ";
    private static final Logger LOG = LoggerFactory.getLogger(Oidc.class);
    private final JwtDecoder jwtDecoder;
    private final AuthenticationConfiguration authenticationConfiguration;
    private final OidcAuthenticationConfiguration oidcAuthenticationConfiguration;
    private final OidcClaimsProvider claimsProvider;
    private final OidcPrincipalLoader oidcPrincipalLoader;
    // Keyed by the configured groups claims, so it holds one loader per claim.
    private final Map<String, OidcGroupsLoader> oidcGroupsLoaders = new ConcurrentHashMap<>();

    public Oidc(
        final JwtDecoder jwtDecoder,
        final OidcClaimsProvider claimsProvider,
        final AuthenticationConfiguration authenticationConfiguration) {
      this.jwtDecoder = Objects.requireNonNull(jwtDecoder);
      this.claimsProvider = Objects.requireNonNull(claimsProvider);
      this.authenticationConfiguration = Objects.requireNonNull(authenticationConfiguration);
      oidcAuthenticationConfiguration = authenticationConfiguration.getOidc();
      oidcPrincipalLoader =
          new OidcPrincipalLoader(
              oidcAuthenticationConfiguration.getUsernameClaim(),
              oidcAuthenticationConfiguration.getClientIdClaim());
    }

    @Override
    public Either<Status, Context> authenticate(final String authorizationHeader) {
      if (!authorizationHeader.startsWith(BEARER_PREFIX)) {
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription(
                "Expected authentication information to start with '%s'".formatted(BEARER_PREFIX)));
      }

      final String tokenValue = authorizationHeader.substring(BEARER_PREFIX.length());
      final Jwt token;
      try {
        token = jwtDecoder.decode(tokenValue);
      } catch (final JwtException e) {
        // Exception details may include the IdP URL or issuer mismatch strings; log them
        // server-side and return a generic status so API callers don't see them.
        LOG.debug("Rejecting bearer token: JWT decode failed", e);
        return Either.left(Status.UNAUTHENTICATED.augmentDescription("Invalid bearer token"));
      }

      final Map<String, Object> claims;
      try {
        claims = claimsProvider.claimsFor(token.getClaims(), tokenValue);
      } catch (final Exception e) {
        LOG.warn("Rejecting bearer token: OIDC claims resolution failed", e);
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription("Failed to resolve OIDC claims"));
      }

      var context = Context.current();
      context = context.withValue(IS_CAMUNDA_USERS_ENABLED, false);
      // With several providers, only some may have a groups claim: use the one of the provider
      // that issued the token.
      final var groupsConfiguration =
          authenticationConfiguration.oidcForIssuer(TokenIssuer.of(claims));
      // The groups of an IdP's groups claim exist only in the IdP, so Camunda can't require them to
      // exist as soon as one provider has a groups claim.
      context =
          context.withValue(
              IS_CAMUNDA_GROUPS_ENABLED, !authenticationConfiguration.isExternalGroupsEnabled());
      if (groupsConfiguration.isGroupsClaimConfigured()) {
        try {
          final var oidcGroupsLoader =
              oidcGroupsLoaders.computeIfAbsent(
                  groupsConfiguration.getGroupsClaim(), OidcGroupsLoader::new);
          context = context.withValue(GROUPS_CLAIMS, oidcGroupsLoader.load(claims));
        } catch (final Exception e) {
          LOG.warn("Rejecting bearer token: OIDC groups loader failed", e);
          return Either.left(
              Status.UNAUTHENTICATED.augmentDescription("Failed to load OIDC groups"));
        }
      }

      final OidcPrincipals principals;
      try {
        principals = oidcPrincipalLoader.load(claims);
      } catch (final Exception e) {
        LOG.warn("Rejecting bearer token: OIDC principal loader failed", e);
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription("Failed to load OIDC principals"));
      }

      if (principals.username() == null && principals.clientId() == null) {
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription(
                "Expected either a username (claim: %s) or client ID (claim: %s) on the token, but no matching claim found"
                    .formatted(
                        oidcAuthenticationConfiguration.getUsernameClaim(),
                        oidcAuthenticationConfiguration.getClientIdClaim())));
      }

      final var preferUsernameClaim = oidcAuthenticationConfiguration.isPreferUsernameClaim();
      if ((preferUsernameClaim && principals.username() != null) || principals.clientId() == null) {
        return Either.right(
            context.withValue(USERNAME, principals.username()).withValue(USER_CLAIMS, claims));
      } else {
        return Either.right(
            context.withValue(CLIENT_ID, principals.clientId()).withValue(USER_CLAIMS, claims));
      }
    }
  }

  final class BasicAuth implements AuthenticationHandler {
    private static final String BASIC_PREFIX = "Basic ";
    private static final Status MALFORMED_CREDENTIALS =
        Status.UNAUTHENTICATED.augmentDescription("Malformed Basic credentials");
    private final UserServices userServices;
    private final PasswordEncoder passwordEncoder;

    public BasicAuth(final UserServices userServices, final PasswordEncoder passwordEncoder) {
      this.userServices = userServices;
      this.passwordEncoder = passwordEncoder;
    }

    @Override
    public Either<Status, Context> authenticate(final String authorizationHeader) {
      if (!authorizationHeader.startsWith(BASIC_PREFIX)) {
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription(
                "Expected authentication information to start with '%s'".formatted(BASIC_PREFIX)));
      }

      final String decodedAuth;
      try {
        decodedAuth =
            new String(
                Base64.getDecoder().decode(authorizationHeader.substring(BASIC_PREFIX.length())));
      } catch (final IllegalArgumentException e) {
        return Either.left(MALFORMED_CREDENTIALS);
      }

      final var authParts = decodedAuth.split(":", 2);
      if (authParts.length < 2) {
        return Either.left(MALFORMED_CREDENTIALS);
      }

      final var username = authParts[0];
      final var password = authParts[1];

      final Optional<UserEntity> userOpt;
      try {
        userOpt = loadUserByUsername(username);
      } catch (final RuntimeException e) {
        return Either.left(
            Status.UNAUTHENTICATED.augmentDescription("Failed to authenticate").withCause(e));
      }

      if (userOpt.isEmpty()) {
        return Either.left(Status.UNAUTHENTICATED.augmentDescription("Invalid credentials"));
      }

      final var user = userOpt.get();
      if (!isPasswordValid(password, user.password())) {
        return Either.left(Status.UNAUTHENTICATED.augmentDescription("Invalid credentials"));
      }

      return Either.right(
          Context.current()
              .withValue(IS_CAMUNDA_GROUPS_ENABLED, true)
              .withValue(IS_CAMUNDA_USERS_ENABLED, true)
              .withValue(USERNAME, user.username()));
    }

    private Optional<UserEntity> loadUserByUsername(final String username) {
      final var userQuery =
          SearchQueryBuilders.userSearchQuery(
              fn -> fn.filter(f -> f.usernames(username)).page(p -> p.size(1)));
      return userServices
          .withAuthentication(CamundaAuthentication.anonymous())
          .search(userQuery)
          .items()
          .stream()
          .filter(Objects::nonNull)
          .findFirst();
    }

    private boolean isPasswordValid(final String password, final String userPassword) {
      return passwordEncoder.matches(password, userPassword);
    }
  }
}
