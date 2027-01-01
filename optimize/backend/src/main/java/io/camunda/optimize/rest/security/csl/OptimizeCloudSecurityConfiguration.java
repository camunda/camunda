/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.CCSaaSCondition;
import io.camunda.optimize.service.util.configuration.security.CloudAuthConfiguration;
import io.camunda.security.core.port.in.OidcProviderConfigurationPort;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.spring.oidc.TokenValidatorFactory;
import java.util.List;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;

/**
 * CCSaaS security wiring for the CSL adoption, active under the cloud profile whenever CSL is
 * active — the default since 8.10 (camunda/camunda#58483), or opted out of with {@code
 * optimize.security.csl.enabled=false} through 8.10. Restores the SaaS org/cluster validation the
 * legacy {@code CCSaaSSecurityConfigurerAdapter} performed, using CSL's host extension points. See
 * <a
 * href="https://github.com/camunda/camunda-security-library/blob/main/docs/adr/0038-optimize-reuses-stateful-oidc-webapp-chain.md">ADR-0038</a>.
 *
 * <p>Mirrors OC's {@code OidcOverrideBeansConfiguration}: one shared {@link TokenValidatorFactory}
 * carries an {@link OptimizeCloudOrganizationValidator} and an {@link
 * OptimizeCloudClusterValidator}. Both are lenient on claim absence, so the single chain serves
 * tokens that carry either claim. While the switch keeps the access store off, Optimize also gates
 * the org role here, and {@link OptimizeCloudComponentAccessPolicy} applies it to every request of
 * a session. With the store on, the token and the login id_token are only checked for membership of
 * the organization, as in OC, and the org roles are matched by the store's mapping rules.
 *
 * <p>The Auth0 {@code audience} authorize-request parameter and the clusterId-derived servlet
 * context path come from configuration, not code: the config compatibility bridge maps the legacy
 * Optimize keys to {@code camunda.security.*}, and CSL injects the {@code audience} parameter
 * natively.
 */
@Configuration
@Conditional(CCSaaSCondition.class)
@ConditionalOnProperty(
    name = "optimize.security.csl.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class OptimizeCloudSecurityConfiguration {

  /**
   * Shared validation for bearer and public-API tokens. Overrides CSL's
   * {@code @ConditionalOnMissingBean} default to append the SaaS org and cluster gates. The
   * organization id and cluster id must be configured: a blank value fails startup rather than
   * silently disabling a gate.
   */
  @Bean
  public TokenValidatorFactory tokenValidatorFactory(
      final OidcProviderConfigurationPort oidcProviderConfigurationPort,
      final ConfigurationService configurationService,
      final CamundaSecurityLibraryProperties cslProperties,
      final Environment environment) {
    final CloudAuthConfiguration cloud = cloudConfig(configurationService);
    final String organizationId = requireConfigured(cloud.getOrganizationId(), "organizationId");
    final String clusterId = requireConfigured(cloud.getClusterId(), "clusterId");
    // Both gates are always added. CCSaaS access control must be enforced, so a blank org or
    // cluster id fails startup above rather than silently dropping a gate and failing open.
    final OAuth2TokenValidator<Jwt> organizationValidator =
        CslAccessStoreCondition.isAccessStoreEnabled(environment)
            ? new OptimizeCloudOrganizationMembershipValidator(organizationId)
            : new OptimizeCloudOrganizationValidator(
                organizationId, OptimizeCloudOrganizationValidator.ALLOWED_ORG_ROLES);
    final var extraValidators =
        List.of(organizationValidator, new OptimizeCloudClusterValidator(clusterId));
    return new TokenValidatorFactory(
        oidcProviderConfigurationPort.getOidcAuthenticationConfigurations(),
        cslProperties.getAuthentication().getOidc().getClockSkew(),
        extraValidators);
  }

  /**
   * Login id_token validation with the store on, as in OC: the shared {@link
   * TokenValidatorFactory}, whose audiences include the webapp client id the id_token is issued to,
   * so the login is checked for membership of the organization like a bearer token.
   */
  @Bean
  @Conditional(CslAccessStoreCondition.class)
  public JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory(
      final TokenValidatorFactory tokenValidatorFactory) {
    final var decoderFactory = new OidcIdTokenDecoderFactory();
    decoderFactory.setJwtValidatorFactory(tokenValidatorFactory::createTokenValidator);
    return decoderFactory;
  }

  private static CloudAuthConfiguration cloudConfig(
      final ConfigurationService configurationService) {
    return configurationService.getAuthConfiguration().getCloudAuthConfiguration();
  }

  private static String requireConfigured(final String value, final String name) {
    if (StringUtils.isBlank(value)) {
      throw new IllegalStateException(
          ("CCSaaS CSL mode requires a non-blank %s: SaaS organization and cluster access control"
                  + " cannot be enforced without it. Check the cloud auth configuration.")
              .formatted(name));
    }
    return value;
  }
}
