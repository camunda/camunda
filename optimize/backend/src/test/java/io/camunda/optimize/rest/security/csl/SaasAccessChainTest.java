/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.camunda.optimize.rest.security.CustomPreAuthenticatedAuthenticationProvider;
import io.camunda.optimize.rest.security.cloud.CCSaaSSecurityConfigurerAdapter;
import io.camunda.optimize.rest.security.cloud.CCSaasAuth0WebSecurityConfig;
import io.camunda.optimize.service.security.AuthCookieService;
import io.camunda.optimize.service.security.SessionService;
import io.camunda.optimize.service.security.UserIdMigrationService;
import io.camunda.optimize.service.security.access.AccessStoreValidation;
import io.camunda.optimize.service.security.access.CslAccessStoreInitializer;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryTenants;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken.TokenType;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.web.context.AbstractSecurityWebApplicationInitializer;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * SaaS access through the real CSL chains, with the access store switched on and off. With the
 * store on, the organization roles are matched by mapping rules configured as the operator sets
 * them, and the token validators only check membership of the organization. With the store off, the
 * org-role checks in code decide and there is no admin API.
 *
 * <p>Built like {@link CslChainIntegrationTest}: no database and no real IdP. Bearer tokens are
 * signed against an in-JVM JWKS server, sessions are put straight into the session repository, and
 * the store is held in memory. The login itself, and so the id_token decoder, is not exercised.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SaasAccessChainTest {

  private static final String ORGANIZATION = "org-1";
  private static final String CLUSTER = "cluster-1";
  private static final String TOKEN_AUDIENCE = "optimize.example.com";
  private static final String ADMIN_API = "/api/admin/roles/search";
  private static final String ENTRY_API = "/api/report/some-id";
  private static final Map<String, Session> SESSION_STORE = new ConcurrentHashMap<>();
  private static final MapSessionRepository SESSION_REPO = new MapSessionRepository(SESSION_STORE);
  private static JwksTestServer server;

  @BeforeAll
  static void startServer() throws Exception {
    server = JwksTestServer.start("saas-access-key");
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop();
    }
  }

  @ParameterizedTest
  @CsvSource({
    // role,        entry, admin API
    "owner,         200,   200",
    "admin,         200,   200",
    "analyst,       200,   403",
    "supportagent,  200,   403",
  })
  void shouldDecideBearerAccessFromTheConfiguredRulesWhenTheStoreDecides(
      final String role, final int entryStatus, final int adminStatus) throws Exception {
    // given
    final var token = userToken(ORGANIZATION, role);

    storeOnRunner()
        .run(
            ctx -> {
              // when / then
              assertThat(bearerCall(ctx, ENTRY_API, token).getStatus())
                  .as("%s entry", role)
                  .isEqualTo(entryStatus);
              assertThat(bearerCall(ctx, ADMIN_API, token).getStatus())
                  .as("%s admin API", role)
                  .isEqualTo(adminStatus);
            });
  }

  @Test
  void shouldDenyBearerAccessWithoutAnAllowedRoleWhenTheStoreDecides() throws Exception {
    // given: a member of the organization whom no seeded rule matches
    final var token = userToken(ORGANIZATION, "developer");

    storeOnRunner()
        .run(
            ctx -> {
              // when / then: the store bearer filter denies with 401 today, see
              // OptimizeStoreBearerAccessFilter#deny
              assertThat(bearerCall(ctx, ENTRY_API, token).getStatus()).isEqualTo(401);
              assertThat(bearerCall(ctx, ADMIN_API, token).getStatus()).isEqualTo(401);
            });
  }

  @Test
  void shouldRejectABearerTokenOfAnotherOrganizationWhenTheStoreDecides() throws Exception {
    // given: an admin of another organization, whom the membership validator rejects
    final var token = userToken("org-2", "admin");

    storeOnRunner()
        .run(
            ctx -> {
              // when / then
              assertThat(bearerCall(ctx, ENTRY_API, token).getStatus()).isEqualTo(401);
              assertThat(bearerCall(ctx, ADMIN_API, token).getStatus()).isEqualTo(401);
            });
  }

  @Test
  void shouldRejectABearerTokenForAnotherAudienceWhenTheStoreDecides() throws Exception {
    // given: an owner's token issued for another API
    final var token = userToken(ORGANIZATION, "owner", "other-api");

    storeOnRunner()
        .run(
            ctx -> {
              // when / then
              assertThat(bearerCall(ctx, ENTRY_API, token).getStatus()).isEqualTo(401);
            });
  }

  @ParameterizedTest
  @CsvSource({
    // role,        entry, admin API
    "owner,         200,   200",
    "analyst,       200,   403",
    // a session without access gets 401 on API calls, as CslChainIntegrationTest pins; on the
    // admin API the admin filter answers first, with 403
    "developer,     401,   403",
  })
  void shouldDecideSessionAccessFromTheConfiguredRulesWhenTheStoreDecides(
      final String role, final int entryStatus, final int adminStatus) {
    storeOnRunner()
        .run(
            ctx -> {
              // given
              final var session = sessionCookie(ctx, ORGANIZATION, role);

              // when / then
              assertThat(sessionCall(ctx, ENTRY_API, session).getStatus())
                  .as("%s entry", role)
                  .isEqualTo(entryStatus);
              assertThat(sessionCall(ctx, ADMIN_API, session).getStatus())
                  .as("%s admin API", role)
                  .isEqualTo(adminStatus);
            });
  }

  @ParameterizedTest
  @CsvSource({
    // role,        entry
    "owner,         200",
    "analyst,       200",
    "supportagent,  200",
    "developer,     401",
  })
  void shouldDecideBearerAccessFromTheOrgRoleWhileTheStoreIsOff(
      final String role, final int entryStatus) throws Exception {
    // given
    final var token = userToken(ORGANIZATION, role);

    storeOffRunner()
        .run(
            ctx -> {
              // when / then
              assertThat(bearerCall(ctx, ENTRY_API, token).getStatus())
                  .as("%s entry", role)
                  .isEqualTo(entryStatus);
              // no admin API: owner and analyst alike reach the downstream chain
              assertThat(ctx).doesNotHaveBean("adminAccessFilter");
            });
  }

  @ParameterizedTest
  @CsvSource({
    // role,        entry
    "owner,         200",
    "analyst,       200",
    "developer,     401",
  })
  void shouldDecideSessionAccessFromTheOrgRoleWhileTheStoreIsOff(
      final String role, final int entryStatus) {
    storeOffRunner()
        .run(
            ctx -> {
              // given
              final var session = sessionCookie(ctx, ORGANIZATION, role);

              // when / then
              assertThat(sessionCall(ctx, ENTRY_API, session).getStatus())
                  .as("%s entry", role)
                  .isEqualTo(entryStatus);
            });
  }

  // -------------------------------------------------------------------------
  // Runners
  // -------------------------------------------------------------------------

  private static WebApplicationContextRunner storeOnRunner() {
    return saasRunner()
        .withPropertyValues("optimize.security.management-identity.enabled=false")
        .withPropertyValues(organizationRoleRules())
        .withBean(InMemoryRoles.class, InMemoryRoles::new)
        .withBean(InMemoryGroups.class, InMemoryGroups::new)
        .withBean(InMemoryTenants.class, InMemoryTenants::new)
        .withBean(InMemoryMappingRules.class, InMemoryMappingRules::new)
        .withBean(InMemoryAuthorizations.class, InMemoryAuthorizations::new)
        .withUserConfiguration(AccessStoreValidation.class, CslAccessStoreInitializer.class);
  }

  /**
   * The organization role rules as the operator configures them, each with direct grants: owners
   * and admins on optimize and optimize-admin, support agents and analysts on optimize only.
   */
  private static String[] organizationRoleRules() {
    final var claimName =
        "$['https://camunda.com/orgs'][?(@.id == '%s')]['roles'][*]".formatted(ORGANIZATION);
    final var prefix = "camunda.security.initialization.";
    final var properties = new ArrayList<String>();
    final var rules =
        Map.of(
            "owner-role-mapping-rule", "owner",
            "admin-role-mapping-rule", "admin",
            "support-agent-role-mapping-rule", "supportagent",
            "analyst-role-mapping-rule", "analyst");
    var index = 0;
    for (final var rule : rules.entrySet()) {
      final var path = prefix + "mapping-rules[" + index++ + "].";
      properties.add(path + "mapping-rule-id=" + rule.getKey());
      properties.add(path + "claim-name=" + claimName);
      properties.add(path + "claim-value=" + rule.getValue());
    }
    final var grants =
        List.of(
            List.of("owner-role-mapping-rule", "optimize"),
            List.of("owner-role-mapping-rule", "optimize-admin"),
            List.of("admin-role-mapping-rule", "optimize"),
            List.of("admin-role-mapping-rule", "optimize-admin"),
            List.of("support-agent-role-mapping-rule", "optimize"),
            List.of("analyst-role-mapping-rule", "optimize"));
    for (int i = 0; i < grants.size(); i++) {
      final var authorization = prefix + "authorizations[" + i + "].";
      properties.add(authorization + "owner-type=MAPPING_RULE");
      properties.add(authorization + "owner-id=" + grants.get(i).get(0));
      properties.add(authorization + "resource-type=COMPONENT");
      properties.add(authorization + "resource-id=" + grants.get(i).get(1));
      properties.add(authorization + "permissions[0]=ACCESS");
    }
    return properties.toArray(String[]::new);
  }

  private static WebApplicationContextRunner storeOffRunner() {
    return saasRunner().withUserConfiguration(OptimizeCloudComponentAccessPolicy.class);
  }

  private static WebApplicationContextRunner saasRunner() {
    return new WebApplicationContextRunner()
        .withBean(ObjectMapper.class, ObjectMapper::new)
        .withBean(SessionRepositoryFilter.class, () -> new SessionRepositoryFilter<>(SESSION_REPO))
        .withPropertyValues(
            "spring.profiles.active=cloud",
            "optimize.security.csl.enabled=true",
            "camunda.security.authentication.catch-all-unhandled-paths-enabled=false",
            "camunda.security.authentication.method=oidc",
            "camunda.security.authentication.oidc.client-id=test-client",
            "camunda.security.authentication.oidc.client-secret=test-secret",
            "camunda.security.authentication.oidc.issuer-uri=" + server.issuerUri(),
            "camunda.security.authentication.oidc.authorization-uri="
                + server.issuerUri()
                + "/auth",
            "camunda.security.authentication.oidc.token-uri=" + server.issuerUri() + "/token",
            "camunda.security.authentication.oidc.jwk-set-uri=" + server.issuerUri() + "/jwks",
            "camunda.security.authentication.oidc.username-claim=sub",
            // as the operator configures SaaS: the webapp client id and the Optimize audience
            "camunda.security.authentication.oidc.audiences=test-client," + TOKEN_AUDIENCE,
            "camunda.security.authentication.oidc.client-id-claim=https://camunda.com/clientId",
            // the initializer reads the organization from here, the validators from the
            // configuration service: production bridges one to the other
            "camunda.security.saas.organization-id=" + ORGANIZATION,
            "camunda.security.saas.cluster-id=" + CLUSTER)
        .withBean(ConfigurationService.class, SaasAccessChainTest::cloudConfiguration)
        .withBean(
            CustomPreAuthenticatedAuthenticationProvider.class,
            () -> mock(CustomPreAuthenticatedAuthenticationProvider.class))
        .withBean(SessionService.class, () -> mock(SessionService.class))
        .withBean(AuthCookieService.class, () -> mock(AuthCookieService.class))
        .withBean(UserIdMigrationService.class, () -> mock(UserIdMigrationService.class))
        .withUserConfiguration(
            CCSaaSSecurityConfigurerAdapter.class,
            CCSaasAuth0WebSecurityConfig.class,
            OptimizeCamundaSecurityConfig.class,
            OptimizeCloudSecurityConfiguration.class,
            OptimizeBearerPermissionConfiguration.class,
            OptimizeComponentAccessConfiguration.class);
  }

  private static ConfigurationService cloudConfiguration() {
    final var configurationService = ConfigurationServiceBuilder.createDefaultConfiguration();
    final var cloud = configurationService.getAuthConfiguration().getCloudAuthConfiguration();
    cloud.setClientId("auth0-client");
    cloud.setClientSecret("auth0-secret");
    cloud.setOrganizationId(ORGANIZATION);
    cloud.setClusterId(CLUSTER);
    return configurationService;
  }

  // -------------------------------------------------------------------------
  // Requests
  // -------------------------------------------------------------------------

  private static MockHttpServletResponse bearerCall(
      final ApplicationContext ctx, final String path, final String token) throws Exception {
    final var request = new MockHttpServletRequest("GET", path);
    request.addHeader("Authorization", "Bearer " + token);
    return call(ctx, request);
  }

  private static MockHttpServletResponse sessionCall(
      final ApplicationContext ctx, final String path, final Cookie session) throws Exception {
    final var request = new MockHttpServletRequest("GET", path);
    request.setCookies(session);
    return call(ctx, request);
  }

  private static MockHttpServletResponse call(
      final ApplicationContext ctx, final MockHttpServletRequest request) throws Exception {
    final var response = new MockHttpServletResponse();
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, response));
    try {
      ctx.getBean(AbstractSecurityWebApplicationInitializer.DEFAULT_FILTER_NAME, Filter.class)
          .doFilter(request, response, new MockFilterChain());
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
    return response;
  }

  private static String userToken(final String organization, final String role) throws Exception {
    return userToken(organization, role, TOKEN_AUDIENCE);
  }

  private static String userToken(
      final String organization, final String role, final String audience) throws Exception {
    final var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(server.kid()).build();
    final var now = Instant.now();
    final var claims =
        new JWTClaimsSet.Builder()
            .subject("user-" + role)
            .issuer(server.issuerUri())
            .audience(audience)
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(60)))
            .claim(
                OptimizeCloudOrganizationValidator.ORGANIZATIONS_CLAIM,
                organizations(organization, role))
            .build();
    final var jwt = new SignedJWT(header, claims);
    jwt.sign(server.signer());
    return jwt.serialize();
  }

  /**
   * A login session whose id_token carries the organizations claim, as Auth0 issues it. The session
   * also holds an authorized client with an unexpired access token, because CSL logs a session out
   * when it finds none.
   */
  @SuppressWarnings("unchecked")
  private static Cookie sessionCookie(
      final ApplicationContext ctx, final String organization, final String role) {
    final var registration =
        ((Iterable<ClientRegistration>) ctx.getBean(ClientRegistrationRepository.class))
            .iterator()
            .next();
    final var now = Instant.now();
    final var idToken =
        new OidcIdToken(
            "id-token",
            now,
            now.plusSeconds(300),
            Map.of(
                "sub",
                "user-" + role,
                "iss",
                server.issuerUri(),
                OptimizeCloudOrganizationValidator.ORGANIZATIONS_CLAIM,
                organizations(organization, role)));
    final var user =
        new DefaultOidcUser(AuthorityUtils.createAuthorityList("ROLE_USER"), idToken, "sub");
    final var authentication =
        new OAuth2AuthenticationToken(
            user, user.getAuthorities(), registration.getRegistrationId());
    final var authorizedClient =
        new OAuth2AuthorizedClient(
            registration,
            user.getName(),
            new OAuth2AccessToken(TokenType.BEARER, "access-token", now, now.plusSeconds(300)));

    final MapSession session = SESSION_REPO.createSession();
    session.setAttribute(
        HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
        new SecurityContextImpl(authentication));
    session.setAttribute(
        HttpSessionOAuth2AuthorizedClientRepository.class.getName() + ".AUTHORIZED_CLIENTS",
        new HashMap<>(Map.of(registration.getRegistrationId(), authorizedClient)));
    SESSION_REPO.save(session);
    return new Cookie(
        "SESSION", Base64.getEncoder().encodeToString(session.getId().getBytes(UTF_8)));
  }

  private static List<Map<String, Object>> organizations(
      final String organization, final String role) {
    return List.of(Map.of("id", organization, "roles", List.of(role)));
  }
}
