/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static io.camunda.optimize.rest.security.csl.OptimizeWebAppProviderAdapter.OPTIMIZE_WEB_APP;

import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.CslManagementIdentityCondition;
import io.camunda.optimize.service.util.configuration.condition.CCSaaSCondition;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import io.camunda.security.core.port.out.AuthorizedComponentsPort;
import io.camunda.security.spring.security.SecurityHeadersCustomizer;
import io.camunda.security.spring.spi.WebAppAccessDeniedHandlerPort;
import io.camunda.security.spring.spi.WebAppProviderPort;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * Enforces access to the Optimize component through CSL's component authorization, driven by the
 * edition's {@link OptimizeComponentAccessPolicy}.
 *
 * <p>{@link OptimizeComponentAccessFilter} asks the policy on every request of an established
 * session, so access ends when the grant is revoked, and a user who may not access Optimize is
 * answered by {@link OptimizeWebAppAccessDeniedAdapter} instead of reaching the application. The
 * filter is added to every chain: Optimize's single page app authenticates its calls with the
 * session cookie, and those calls are served by the API chain. Bearer requests stay unaffected,
 * because {@link OptimizeWebAppProviderAdapter} claims login sessions only.
 *
 * <p>{@link WebAppProviderPort} and {@link WebAppAccessDeniedHandlerPort} are deliberately not
 * exposed as beans. Their presence makes CSL build its own {@code WebAppAuthorizationCheckFilter},
 * which exempts requests by the shape of their URI, and Optimize must not exempt any, see {@link
 * OptimizeComponentAccessFilter}.
 */
@Configuration
@ConditionalOnProperty(
    name = "optimize.security.csl.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class OptimizeComponentAccessConfiguration {

  /*
   * The check port the filters ask. In SaaS and while Management Identity decides, it is
   * Optimize's adapter over the edition's policy. When the access store decides, neither bean
   * exists, so CSL registers its own AuthorizationService over the store adapters.
   */

  @Bean
  @Conditional({CCSaaSCondition.class, CslAccessStoreCondition.Absent.class})
  public AuthorizationCheckPort saasAuthorizationCheckPort(
      final OptimizeComponentAccessPolicy policy) {
    return new OptimizeComponentAuthorizationAdapter(policy);
  }

  @Bean
  @Conditional(CslManagementIdentityCondition.class)
  public AuthorizationCheckPort managementIdentityAuthorizationCheckPort(
      final OptimizeComponentAccessPolicy policy) {
    return new OptimizeComponentAuthorizationAdapter(policy);
  }

  /** Feeds {@code authorizedComponents} of the current user reported by {@code /me}. */
  @Bean
  @ConditionalOnBean(OptimizeComponentAccessPolicy.class)
  public AuthorizedComponentsPort authorizedComponentsPort(
      final OptimizeComponentAccessPolicy policy) {
    return authentication ->
        policy.checkAccess(authentication).isRight() ? List.of(OPTIMIZE_WEB_APP) : List.of();
  }

  /** The same, asking CSL's check port, when the access store decides and there is no policy. */
  @Bean
  @Conditional(CslAccessStoreCondition.class)
  public AuthorizedComponentsPort storeAuthorizedComponentsPort(
      final AuthorizationCheckPort authorizationCheckPort) {
    return authentication ->
        authorizationCheckPort
                .check(authentication, OptimizeStoreBearerAccessFilter.OPTIMIZE_ACCESS)
                .isRight()
            ? List.of(OPTIMIZE_WEB_APP)
            : List.of();
  }

  /**
   * Guards the access admin API with ACCESS on {@code optimize-admin}, when the access store
   * decides access. Added after the request binding, so a session's access token is readable.
   */
  @Bean
  @Conditional(CslAccessStoreCondition.class)
  public SecurityHeadersCustomizer adminAccessFilter(
      final AuthorizationCheckPort authorizationCheckPort,
      final CamundaAuthenticationProvider authenticationProvider) {
    final var filter =
        new OptimizeAdminAccessFilter(authenticationProvider, authorizationCheckPort);
    return http -> http.addFilterAfter(filter, AuthorizationFilter.class);
  }

  /**
   * Adds the component check to every chain, so a session-authenticated API call is checked as
   * well, and binds the chain's request so the check can read the session's access token. Both
   * filters are {@code OncePerRequestFilter}s and the same instances on every chain, so each runs
   * once per request.
   */
  @Bean
  public SecurityHeadersCustomizer componentAccessFilters(
      final AuthorizationCheckPort authorizationCheckPort,
      final CamundaAuthenticationProvider authenticationProvider) {
    final var bindingFilter = new OptimizeRequestContextBindingFilter();
    final var componentAccessFilter =
        new OptimizeComponentAccessFilter(
            new OptimizeWebAppProviderAdapter(),
            authorizationCheckPort,
            new OptimizeWebAppAccessDeniedAdapter(),
            authenticationProvider);
    return http -> {
      http.addFilterBefore(bindingFilter, AuthorizationFilter.class);
      http.addFilterAfter(componentAccessFilter, AuthorizationFilter.class);
    };
  }
}
