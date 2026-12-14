/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static java.util.stream.Collectors.toMap;

import io.camunda.authentication.pt.PhysicalTenantOidcProviders;
import io.camunda.security.api.context.CamundaAuthenticationConverter;
import io.camunda.security.api.context.MembershipResolutionContextPropagator;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.security.api.model.config.oidc.OidcConfiguration;
import io.camunda.security.api.model.config.oidc.OidcPrincipalClaims;
import io.camunda.security.core.authz.LazyTokenClaimsConverter;
import io.camunda.security.core.port.in.OidcProviderConfigurationPort;
import io.camunda.security.core.port.out.MembershipPort;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.spring.annotation.ConditionalOnAuthenticationMethod;
import io.camunda.security.spring.converter.AdditionalJwkSetUrisByRegistrationId;
import io.camunda.security.spring.converter.OidcTokenAuthenticationConverter;
import io.camunda.security.spring.converter.TokenClaimsConvertersByIssuer;
import io.camunda.security.spring.handler.OAuth2AuthenticationExceptionHandler;
import io.camunda.security.spring.oidc.AssertionJwkProvider;
import io.camunda.security.spring.oidc.FailSoftOidcUserService;
import io.camunda.security.spring.oidc.OidcAccessTokenDecoderFactory;
import io.camunda.security.spring.oidc.ScopedClientRegistrationFactory;
import io.camunda.security.spring.oidc.ScopedOidcClaimsProviderFactory;
import io.camunda.security.spring.oidc.TokenValidatorFactory;
import io.camunda.spring.utils.ConditionalOnSecondaryStorageEnabled;
import io.camunda.spring.utils.PhysicalTenantAuthConfigurations;
import io.micrometer.common.KeyValues;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.endpoint.NimbusJwtClientAuthenticationParametersConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.jose.jws.JwsAlgorithm;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

/**
 * Host-side OIDC bean overrides. Lifted verbatim from the previous {@code
 * WebSecurityConfig.OidcConfiguration} nested class so the consolidated CSL filter chains pick up
 * OC's bespoke OIDC machinery (multi-IdP, issuer-aware JWT decoding, {@code private_key_jwt},
 * observability instrumentation) instead of the library's defaults — CSL backs off via
 * {@code @ConditionalOnMissingBean} when these beans are present.
 */
@Configuration
@ConditionalOnAuthenticationMethod(AuthenticationMethod.OIDC)
public class OidcOverrideBeansConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(OidcOverrideBeansConfiguration.class);

  private static final String CAMUNDA_AUTHENTICATION_OBSERVATION_NAME =
      "camunda_authentication_external_requests";
  private static final KeyValues CAMUNDA_AUTHENTICATION_OBSERVATION_DOMAIN_IDENTITY_TAGS =
      KeyValues.of("domain", "identity");

  // Spring Security's FilterChainProxy registers at SecurityProperties.DEFAULT_FILTER_ORDER (-100).
  private static final int UNKNOWN_OIDC_REGISTRATION_ID_FILTER_ORDER = -102;

  private final CamundaSecurityLibraryProperties cslProperties;

  public OidcOverrideBeansConfiguration(final CamundaSecurityLibraryProperties cslProperties) {
    this.cslProperties = cslProperties;
  }

  @PostConstruct
  public void verifyOidcConfiguration() {
    final List<ConfiguredUser> users = cslProperties.getInitialization().getUsers();
    if (users != null && !users.isEmpty()) {
      throw new IllegalStateException(
          "Creation of initial users is not supported with `OIDC` authentication method");
    }
  }

  @Bean
  public LazyTokenClaimsConverter tokenClaimsConverter(
      final CamundaSecurityLibraryProperties cslProperties,
      final MembershipPort membershipPort,
      final MembershipResolutionContextPropagator membershipResolutionContextPropagator) {
    final var oidcConfig = cslProperties.getAuthentication().getOidc();
    return new LazyTokenClaimsConverter(
        oidcConfig.getUsernameClaim(),
        oidcConfig.getClientIdClaim(),
        oidcConfig.isPreferUsernameClaim(),
        membershipPort,
        membershipResolutionContextPropagator);
  }

  /**
   * REST bearer-token converter.
   *
   * <p>Per-issuer: {@code tokenClaimsConvertersByIssuer} (CSL's map, keyed by {@code iss}) resolves
   * a token from any configured provider with that provider's own claim config, not the primary
   * provider's (issue #61920); it serves the cluster/default surface.
   *
   * <p>Physical-tenant-aware: when physical tenants are configured, a token on {@code
   * /physical-tenants/<id>/v2/**} is resolved with that tenant's own claim config. This is required
   * because {@code physicalTenantClusterAuthUnification} collapses the cluster config onto the
   * default tenant, so the per-issuer map alone holds only the default tenant's providers and a
   * non-default tenant's token would otherwise be rejected with {@code 401}
   * (camunda/camunda#64685). See {@link PhysicalTenantAwareOidcTokenAuthenticationConverter} for
   * why selection is keyed by tenant rather than issuer.
   */
  @Bean
  public CamundaAuthenticationConverter<Authentication> oidcTokenAuthenticationConverter(
      final LazyTokenClaimsConverter tokenClaimsConverter,
      final OidcClaimsProvider oidcClaimsProvider,
      final ObjectProvider<TokenClaimsConvertersByIssuer> tokenClaimsConvertersByIssuer,
      final MembershipPort membershipPort,
      final MembershipResolutionContextPropagator membershipResolutionContextPropagator,
      final ScopedOidcClaimsProviderFactory scopedOidcClaimsProviderFactory,
      final Environment environment) {
    final var perIssuerConverters = tokenClaimsConvertersByIssuer.getIfAvailable();
    if (perIssuerConverters == null || perIssuerConverters.byIssuer().isEmpty()) {
      LOG.info(
          "No per-issuer OIDC token claims converters configured; every bearer token is"
              + " classified using the default provider's claim config");
    } else {
      LOG.info(
          "Per-issuer OIDC token claims converters configured for issuers {}; bearer tokens from"
              + " any other issuer fall back to the default provider's claim config",
          perIssuerConverters.byIssuer().keySet());
    }
    // Cluster/default surface (unprefixed /v2 and /physical-tenants/default): root claim config +
    // the
    // per-issuer map (#61920). physicalTenantClusterAuthUnification already collapses the cluster
    // config onto the default tenant, so the default tenant is served by this converter, not a
    // rebuilt one — hence it is deliberately excluded from the per-tenant map below.
    final var defaultConverter =
        new OidcTokenAuthenticationConverter(
            tokenClaimsConverter, oidcClaimsProvider, perIssuerConverters);
    // One converter per NON-DEFAULT physical tenant, each built from that tenant's resolved OIDC
    // config (#64685). When no physical tenants are configured the map is empty and the plain
    // default converter is returned unchanged — so non-physical-tenant deployments behave exactly
    // as
    // before, and consumers that inject the concrete OidcTokenAuthenticationConverter still get it.
    final Map<String, CamundaAuthenticationConverter<Authentication>> convertersByPhysicalTenant =
        new LinkedHashMap<>();
    PhysicalTenantAuthConfigurations.forAllPhysicalTenants(environment)
        .forEach(
            (physicalTenantId, authentication) -> {
              if (!DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)) {
                convertersByPhysicalTenant.put(
                    physicalTenantId,
                    buildPhysicalTenantConverter(
                        physicalTenantId,
                        authentication,
                        scopedOidcClaimsProviderFactory,
                        membershipPort,
                        membershipResolutionContextPropagator));
              }
            });
    if (convertersByPhysicalTenant.isEmpty()) {
      return defaultConverter;
    }
    // Mirror the per-issuer log above: a one-time record, at bean-build time, of exactly which
    // tenants got a dedicated claim converter — so an operator can confirm the expected tenants are
    // covered and spot a missing one (every other tenant, and the cluster surface, uses the
    // default).
    LOG.info(
        "Physical-tenant-aware OIDC bearer-token conversion enabled; dedicated claim converters"
            + " built for physical tenants {}; any other tenant and the cluster surface use the"
            + " default claim converter",
        convertersByPhysicalTenant.keySet());
    return new PhysicalTenantAwareOidcTokenAuthenticationConverter(
        convertersByPhysicalTenant, defaultConverter);
  }

  /**
   * Builds the bearer-token converter for a single physical tenant from its resolved {@link
   * AuthenticationConfiguration}: the flat {@code oidc.*} slot is the default claim config, and
   * every provider that declares an {@code issuer-uri} (the flat slot plus each {@code
   * providers.oidc.<id>}) contributes an issuer-keyed converter built from its own claim settings —
   * so a tenant that itself fronts multiple IdPs still resolves each token with the issuing
   * provider's claims.
   *
   * <p>A token that the tenant's scoped decoder verified carries the principal claims of the
   * provider that verified it, and is mapped with those; the issuer-keyed converters serve tokens
   * without them.
   *
   * <p>The {@link OidcClaimsProvider} (UserInfo augmentation) is built per tenant from the tenant's
   * own configuration via {@link ScopedOidcClaimsProviderFactory}, mirroring the gRPC path: a
   * tenant can enable UserInfo augmentation even when the cluster default disables it, and vice
   * versa.
   */
  private static CamundaAuthenticationConverter<Authentication> buildPhysicalTenantConverter(
      final String physicalTenantId,
      final AuthenticationConfiguration authentication,
      final ScopedOidcClaimsProviderFactory scopedOidcClaimsProviderFactory,
      final MembershipPort membershipPort,
      final MembershipResolutionContextPropagator membershipResolutionContextPropagator) {
    final var flat = authentication.getOidc();
    final var defaultClaimsConverter =
        new LazyTokenClaimsConverter(
            flat.getUsernameClaim(),
            flat.getClientIdClaim(),
            flat.isPreferUsernameClaim(),
            membershipPort,
            membershipResolutionContextPropagator);
    final Map<String, LazyTokenClaimsConverter> byIssuer = new LinkedHashMap<>();
    if (hasText(flat.getIssuerUri()) && hasText(flat.getClientId())) {
      byIssuer.put(flat.getIssuerUri(), defaultClaimsConverter);
    }
    authentication
        .getProviders()
        .getOidc()
        .forEach(
            (registrationId, provider) -> {
              if (hasText(provider.getIssuerUri())) {
                // the provider uses the tenant's claims for each claim that it does not set
                final var claims = OidcPrincipalClaims.resolve(provider, flat);
                byIssuer.putIfAbsent(
                    provider.getIssuerUri(),
                    new LazyTokenClaimsConverter(
                        claims.usernameClaim(),
                        claims.clientIdClaim(),
                        claims.preferUsernameClaim(),
                        membershipPort,
                        membershipResolutionContextPropagator));
              }
            });
    final var claimsProvider =
        scopedOidcClaimsProviderFactory.buildClaimsProvider(
            authentication, "physical tenant '" + physicalTenantId + "'");
    // The tenant's scoped decoder tags each token it verifies with the principal claims of the
    // provider that verified it (a VerifiedJwt, camunda-security-library ADR-0038). Mapping by
    // those claims, rather than by issuer, keeps a provider's settings also when its issuer-uri
    // differs from the token's iss only by a trailing slash (#61896). The issuer map stays for
    // tokens that carry no such tag.
    final Map<OidcPrincipalClaims, LazyTokenClaimsConverter> byPrincipalClaims =
        new ConcurrentHashMap<>();
    return new OidcTokenAuthenticationConverter(
        defaultClaimsConverter,
        claimsProvider,
        new TokenClaimsConvertersByIssuer(
            byIssuer,
            claims ->
                byPrincipalClaims.computeIfAbsent(
                    claims,
                    c ->
                        new LazyTokenClaimsConverter(
                            c.usernameClaim(),
                            c.clientIdClaim(),
                            c.preferUsernameClaim(),
                            membershipPort,
                            membershipResolutionContextPropagator))));
  }

  private static boolean hasText(final String value) {
    return value != null && !value.isBlank();
  }

  /**
   * Fallback {@link MeterRegistry} for test / minimal Spring contexts that don't configure the
   * standard Spring Boot auto-configured {@code CompositeMeterRegistry}. In real deployments the
   * app-wide registry wins via {@link ConditionalOnMissingBean} and metrics land on a scraped
   * backend (Prometheus / OTLP / etc.) rather than the in-memory sink.
   */
  @Bean
  @ConditionalOnMissingBean(MeterRegistry.class)
  public MeterRegistry oidcFallbackMeterRegistry() {
    return new SimpleMeterRegistry();
  }

  /**
   * HTTP client used by {@link OidcClaimsProvider} implementations to call the IdP's {@code
   * /userinfo} endpoint. Registered as a Spring-managed bean so its lifecycle is bound to the
   * application context — {@code close()} on shutdown releases the JDK selector + executor threads.
   * Can be overridden by registering a bean of the same name.
   *
   * <p>SSL context is sourced from the {@code oidc-userinfo} entry in {@link SslBundles} when
   * present, so enterprise deployments with custom CA trust under {@code spring.ssl.bundle.*} apply
   * automatically. Falls back to JDK default.
   */
  @Bean(destroyMethod = "close", name = "oidcUserInfoHttpClient")
  @ConditionalOnMissingBean(name = "oidcUserInfoHttpClient")
  public HttpClient oidcUserInfoHttpClient(
      @Autowired(required = false) final SslBundles sslBundles) {
    // Redirects are NOT followed. The JDK HttpClient would re-send the Authorization: Bearer
    // header to the redirect target, which would leak the access token to an attacker-controlled
    // URL if the IdP's /userinfo responded with a 3xx (misconfiguration, open-redirect vuln,
    // hijacked CDN). OIDC Core does not require redirects on /userinfo; any 3xx surfaces as a
    // non-2xx via OidcUserInfoClient.fetch() and degrades to JWT-only claims.
    final HttpClient.Builder builder =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER);
    if (sslBundles != null) {
      try {
        final var bundle = sslBundles.getBundle("oidc-userinfo");
        builder.sslContext(bundle.createSslContext());
        LOG.info(
            "OIDC UserInfo HTTP client using SSL bundle 'oidc-userinfo' "
                + "(custom truststore / trust material)");
      } catch (final NoSuchSslBundleException e) {
        LOG.debug(
            "No 'oidc-userinfo' SSL bundle configured; OIDC UserInfo HTTP client "
                + "uses JDK default SSLContext");
      }
    }
    return builder.build();
  }

  @Bean
  public CamundaAuthenticationConverter<Authentication> oidcUserAuthenticationConverter(
      final OAuth2AuthorizedClientRepository authorizedClientRepository,
      final OidcAccessTokenDecoderFactory oidcAccessTokenDecoderFactory,
      final LazyTokenClaimsConverter tokenClaimsConverter,
      final HttpServletRequest request,
      final OidcProviderConfigurationPort oidcProviderRepository,
      final AdditionalJwkSetUrisByRegistrationId additionalJwkSetUrisByRegistrationId,
      final MembershipPort membershipPort,
      final MembershipResolutionContextPropagator membershipResolutionContextPropagator,
      final Environment environment,
      final PhysicalTenantOidcSettingsRegistry physicalTenantOidcSettings) {
    return new ProviderAwareOidcUserAuthenticationConverter(
        authorizedClientRepository,
        oidcAccessTokenDecoderFactory,
        tokenClaimsConverter,
        request,
        additionalJwkSetUrisByRegistrationId,
        buildPreferIdTokenClaimsByRegistrationId(
            oidcProviderRepository.getOidcAuthenticationConfigurations()),
        PhysicalTenantOidcProviders.tokenClaimsConverters(
            PhysicalTenantOidcProviders.defaultTenantNamedProviders(environment),
            cslProperties.getAuthentication().getOidc(),
            membershipPort,
            membershipResolutionContextPropagator),
        buildIdentityClaimsByRegistrationId(environment),
        physicalTenantOidcSettings);
  }

  /**
   * Resolves the OIDC settings of every non-default physical tenant once, for both the ID-token
   * decoder factory and the user authentication converter.
   */
  @Bean
  public PhysicalTenantOidcSettingsRegistry physicalTenantOidcSettings(
      final Environment environment,
      final MembershipPort membershipPort,
      final MembershipResolutionContextPropagator membershipResolutionContextPropagator) {
    final Map<String, PhysicalTenantOidcSettings> settingsByTenant = new LinkedHashMap<>();
    PhysicalTenantOidcProviders.byPhysicalTenant(environment)
        .forEach(
            (physicalTenantId, tenant) -> {
              final var providers = tenant.providers();
              final var validatorFactory = newTokenValidatorFactory(cslProperties, providers);
              settingsByTenant.put(
                  physicalTenantId,
                  new PhysicalTenantOidcSettings(
                      buildIdTokenDecoderFactory(validatorFactory, providers),
                      PhysicalTenantOidcProviders.tokenClaimsConverters(
                          providers,
                          tenant.defaultSlot(),
                          membershipPort,
                          membershipResolutionContextPropagator),
                      PhysicalTenantOidcProviders.identityClaimsByRegistrationId(
                          providers, tenant.defaultSlot())));
            });
    return new PhysicalTenantOidcSettingsRegistry(settingsByTenant);
  }

  private Map<String, List<String>> buildIdentityClaimsByRegistrationId(
      final Environment environment) {
    final Map<String, List<String>> identityClaims =
        new LinkedHashMap<>(
            PhysicalTenantOidcProviders.identityClaimsByRegistrationId(
                PhysicalTenantOidcProviders.defaultTenantNamedProviders(environment),
                cslProperties.getAuthentication().getOidc()));
    // The root default slot is not a named provider, so normalize its URI-valued identity claims
    // (e.g. iss) under the default registration id too, matching the scoped registrations.
    identityClaims.put(
        OidcConfiguration.DEFAULT_REGISTRATION_ID,
        PhysicalTenantOidcProviders.identityClaims(cslProperties.getAuthentication().getOidc()));
    return identityClaims;
  }

  @Bean
  public TokenValidatorFactory tokenValidatorFactory(
      final CamundaSecurityLibraryProperties cslProperties,
      final OidcProviderConfigurationPort oidcAuthenticationConfigurationRepository) {
    return newTokenValidatorFactory(
        cslProperties,
        oidcAuthenticationConfigurationRepository.getOidcAuthenticationConfigurations());
  }

  private static TokenValidatorFactory newTokenValidatorFactory(
      final CamundaSecurityLibraryProperties cslProperties,
      final Map<String, OidcConfiguration> providers) {
    // SaaS validators stay in the host. The CSL factory composes the base validator chain
    // (timestamp + optional audience) and tacks on the host's SaaS validators via extras.
    return new TokenValidatorFactory(
        providers,
        cslProperties.getAuthentication().getOidc().getClockSkew(),
        SaasTokenValidators.of(cslProperties.getSaas()));
  }

  /**
   * ID-token decoder factory shared by every oauth2Login chain. Spring caches decoders by
   * registration id, and a registration id can be shared by the root and several physical tenants
   * with different issuers, so the decoder factory of the request's physical tenant is used. The
   * default tenant and requests outside any tenant use the root factory.
   */
  @Bean
  public JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory(
      final TokenValidatorFactory tokenValidatorFactory,
      final OidcProviderConfigurationPort oidcAuthenticationConfigurationRepository,
      final PhysicalTenantOidcSettingsRegistry physicalTenantOidcSettings) {
    final var rootFactory =
        buildIdTokenDecoderFactory(
            tokenValidatorFactory,
            oidcAuthenticationConfigurationRepository.getOidcAuthenticationConfigurations());
    return clientRegistration -> {
      final var settings = physicalTenantOidcSettings.current();
      final var factory = settings == null ? rootFactory : settings.idTokenDecoderFactory();
      return factory.createDecoder(clientRegistration);
    };
  }

  private JwtDecoderFactory<ClientRegistration> buildIdTokenDecoderFactory(
      final TokenValidatorFactory tokenValidatorFactory,
      final Map<String, OidcConfiguration> oidcAuthenticationConfigurations) {
    final var decoderFactory = new OidcIdTokenDecoderFactory();
    decoderFactory.setJwtValidatorFactory(tokenValidatorFactory::createTokenValidator);

    // Only the providers that CSL uses. CSL drops a provider block whose client type contradicts
    // its other properties: it warns once and then behaves as if nobody configured that provider
    // (camunda-security-library ADR-0042). Such a block never gets a ClientRegistration, so it
    // never asks for an algorithm, but an invalid id-token-algorithm on it would stop the start
    // of the application here. See https://github.com/camunda/camunda/issues/70767.
    final Map<String, JwsAlgorithm> algorithmByRegistrationId =
        ScopedClientRegistrationFactory.withoutUnusableRegistrations(
                oidcAuthenticationConfigurations)
            .entrySet()
            .stream()
            .collect(
                toMap(Map.Entry::getKey, e -> parseAlgorithm(e.getValue().getIdTokenAlgorithm())));
    decoderFactory.setJwsAlgorithmResolver(
        clientRegistration ->
            algorithmByRegistrationId.getOrDefault(
                clientRegistration.getRegistrationId(), SignatureAlgorithm.RS256));
    return decoderFactory;
  }

  private SignatureAlgorithm parseAlgorithm(final String algorithm) {
    final SignatureAlgorithm value = SignatureAlgorithm.from(algorithm);
    if (value == null) {
      throw new IllegalStateException("Unsupported signature algorithm: " + algorithm);
    }
    return value;
  }

  private static Map<String, Boolean> buildPreferIdTokenClaimsByRegistrationId(
      final Map<String, OidcConfiguration> providers) {
    return providers.entrySet().stream()
        .filter(entry -> entry.getValue().isPreferIdTokenClaims())
        .collect(toMap(Map.Entry::getKey, entry -> Boolean.TRUE));
  }

  @Bean
  public OidcTokenEndpointCustomizer oidcTokenEndpointCustomizer(
      final AssertionJwkProvider assertionJwkProvider,
      final ObjectProvider<ObservationRegistry> observationRegistry) {
    return new OidcTokenEndpointCustomizer(
        assertionJwkProvider,
        restClient(observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP)));
  }

  @Bean
  public OAuth2AuthorizedClientManager authorizedClientManager(
      final ClientRegistrationRepository registrations,
      final OAuth2AuthorizedClientRepository authorizedClientRepository,
      final AssertionJwkProvider assertionJwkProvider,
      final ObjectProvider<ObservationRegistry> observationRegistry) {

    final var manager =
        new DefaultOAuth2AuthorizedClientManager(registrations, authorizedClientRepository);

    // we build a refresh token flow client manually to add support for private_key_jwt
    final var refreshClient = new RestClientRefreshTokenTokenResponseClient();
    refreshClient.setRestClient(
        restClient(observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP)));
    final var assertionConverter =
        new NimbusJwtClientAuthenticationParametersConverter<OAuth2RefreshTokenGrantRequest>(
            registration -> assertionJwkProvider.createJwk(registration.getRegistrationId()));
    refreshClient.addParametersConverter(assertionConverter);

    final OAuth2AuthorizedClientProvider provider =
        OAuth2AuthorizedClientProviderBuilder.builder()
            .authorizationCode()
            .refreshToken(c -> c.accessTokenResponseClient(refreshClient))
            .clientCredentials()
            .build();

    manager.setAuthorizedClientProvider(provider);
    return manager;
  }

  @Bean
  public OidcUserService oidcUserService(
      final ObjectProvider<ObservationRegistry> observationRegistry) {
    final var oauthUserService = new DefaultOAuth2UserService();

    // see DefaultOAuth2UserService#setRestOperations for the minimum handlers/converters required
    final var restTemplate = new RestTemplate();
    restTemplate.setErrorHandler(new OAuth2ErrorResponseErrorHandler());

    // instrument user service requests so we can track them via metrics
    restTemplate.setObservationConvention(
        new CustomDefaultClientRequestObservationConvention(
            CAMUNDA_AUTHENTICATION_OBSERVATION_NAME,
            CAMUNDA_AUTHENTICATION_OBSERVATION_DOMAIN_IDENTITY_TAGS));
    restTemplate.setObservationRegistry(
        observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP));

    oauthUserService.setRestOperations(restTemplate);

    // keep the library's fail-soft behavior (continue login on ID-token claims when /userinfo
    // rejects the access token), which overriding its default bean would otherwise drop
    return new FailSoftOidcUserService(oauthUserService);
  }

  /**
   * Runs before Spring Security's filter chain (order {@code -100}) so that an unknown registration
   * id never reaches the authorization request resolver; see {@link
   * UnknownOidcRegistrationIdFilter}.
   */
  @Bean
  public FilterRegistrationBean<UnknownOidcRegistrationIdFilter> unknownOidcRegistrationIdFilter(
      final ObjectProvider<ClientRegistrationRepository> clientRegistrationRepository) {
    final var registration =
        new FilterRegistrationBean<>(
            new UnknownOidcRegistrationIdFilter(clientRegistrationRepository));
    registration.setOrder(UNKNOWN_OIDC_REGISTRATION_ID_FILTER_ORDER);
    return registration;
  }

  /**
   * OAuth2 login failure handler bean exposed for the library's OIDC webapp chain. Lifted from the
   * inline {@code .oauth2Login(...).failureHandler(new OAuth2AuthenticationExceptionHandler())} in
   * the previous {@code WebSecurityConfig.OidcConfiguration#oidcWebappSecurity}.
   */
  @Bean
  @ConditionalOnSecondaryStorageEnabled
  @ConditionalOnMissingBean(name = "oauth2AuthenticationFailureHandler")
  public AuthenticationFailureHandler oauth2AuthenticationFailureHandler() {
    return new OAuth2AuthenticationExceptionHandler();
  }

  private RestClient restClient(final ObservationRegistry observationRegistry) {
    // The message converters are taken from the expected rest client in
    // AbstractRestClientOAuth2AccessTokenResponseClient
    return RestClient.builder()
        .observationConvention(
            new CustomDefaultClientRequestObservationConvention(
                CAMUNDA_AUTHENTICATION_OBSERVATION_NAME,
                CAMUNDA_AUTHENTICATION_OBSERVATION_DOMAIN_IDENTITY_TAGS))
        .messageConverters(
            (messageConverters) -> {
              messageConverters.clear();
              messageConverters.add(new FormHttpMessageConverter());
              messageConverters.add(new OAuth2AccessTokenResponseHttpMessageConverter());
            })
        .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
        .observationRegistry(observationRegistry)
        .build();
  }
}
